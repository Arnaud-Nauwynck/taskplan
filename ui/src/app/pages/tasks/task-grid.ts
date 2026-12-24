import { HttpErrorResponse } from '@angular/common/http';
import {
  AfterViewInit,
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  OnDestroy,
  computed,
  effect,
  inject,
  input,
  signal,
  viewChild,
} from '@angular/core';
import {
  AllCommunityModule,
  ColDef,
  CellEditRequestEvent,
  GridApi,
  GridOptions,
  ModuleRegistry,
  createGrid,
  themeQuartz,
} from 'ag-grid-community';
import { ApiService, Lease, MergePatch, Task } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceStore } from '../../core/informer/resource-store';
import { STATUS_COLUMNS } from '../board/board.model';
import { EditableField, TaskRow, buildRows, editPatch, formatAge } from './task-grid.model';

ModuleRegistry.registerModules([AllCommunityModule]);

/** Priority order with the unset priorities last. */
function sortPriority(a: number | null, b: number | null): number {
  if (a === null || b === null) {
    return a === b ? 0 : a === null ? 1 : -1;
  }
  return a - b;
}

/**
 * Task grid of one plan (AG Grid Community, client-side row model). Rows come from the task and lease informers, so
 * the grid stays live without refetching. Filter and sort run in the browser. Status, priority and labels are edited
 * inline with a merge-patch; the server's answer (for example an admission error) is shown above the grid.
 */
@Component({
  selector: 'tp-task-grid',
  templateUrl: './task-grid.html',
  styleUrl: './task-grid.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class TaskGrid implements AfterViewInit, OnDestroy {
  private readonly registry = inject(InformerRegistry);
  private readonly api = inject(ApiService);

  /** The plan whose tasks are shown; bound from the route. */
  readonly plan = input.required<string>();

  private readonly host = viewChild.required<ElementRef<HTMLElement>>('grid');
  private grid: GridApi<TaskRow> | null = null;

  private readonly taskStore = signal<ResourceStore<Task> | null>(null);
  private readonly leaseStore = signal<ResourceStore<Lease> | null>(null);
  readonly connection = computed(() => this.taskStore()?.status() ?? 'idle');
  private readonly tasks = computed(() => this.taskStore()?.items() ?? []);
  private readonly leases = computed(() => this.leaseStore()?.items() ?? []);
  /** Rows rebuilt whenever the tasks or the leases change. */
  readonly rows = computed(() => buildRows(this.tasks(), this.leases()));

  /** Text of the quick filter: matched against every column. */
  readonly filterText = signal('');
  /** The last inline edit the server refused, or null. */
  readonly editError = signal<string | null>(null);

  readonly columnDefs: ColDef<TaskRow>[] = [
    { field: 'shortId', headerName: 'Id', width: 110, filter: 'agTextColumnFilter', sort: 'asc', comparator: compareIds },
    { field: 'title', headerName: 'Title', flex: 3, minWidth: 220, filter: 'agTextColumnFilter' },
    {
      field: 'status',
      headerName: 'Status',
      width: 130,
      editable: true,
      cellEditor: 'agSelectCellEditor',
      cellEditorParams: { values: [...STATUS_COLUMNS] },
      filter: 'agSetColumnFilter',
    },
    {
      field: 'priority',
      headerName: 'Priority',
      width: 110,
      editable: true,
      cellEditor: 'agNumberCellEditor',
      comparator: sortPriority,
      filter: 'agNumberColumnFilter',
    },
    { field: 'kind', headerName: 'Kind', width: 110, filter: 'agSetColumnFilter' },
    {
      field: 'ready',
      headerName: 'Ready',
      width: 90,
      filter: 'agSetColumnFilter',
      valueFormatter: (params) => (params.value ? 'ready' : ''),
    },
    {
      field: 'holder',
      headerName: 'Holder',
      width: 150,
      editable: false,
      filter: 'agTextColumnFilter',
      valueFormatter: (params) => params.value || '',
    },
    { field: 'labels', headerName: 'Labels', flex: 2, minWidth: 180, editable: true, filter: 'agTextColumnFilter' },
    {
      headerName: 'Age',
      field: 'created',
      width: 90,
      valueFormatter: (params) => formatAge(String(params.value ?? '')),
      comparator: (a: string, b: string) => Date.parse(a) - Date.parse(b),
    },
    { field: 'updated', headerName: 'Updated', width: 170, comparator: compareTimes, valueFormatter: (params) => formatTime(params.value) },
  ];

  readonly gridOptions: GridOptions<TaskRow> = {
    columnDefs: this.columnDefs,
    theme: themeQuartz,
    defaultColDef: { sortable: true, resizable: true, filter: true },
    getRowId: (params) => params.data.id,
    // Edits do not change the row: the grid asks through onCellEditRequest, the server answers, and the watch
    // updates the row. A refused edit therefore leaves the cell at its stored value.
    readOnlyEdit: true,
    onCellEditRequest: (event) => this.onCellEditRequest(event),
    animateRows: false,
    rowSelection: { mode: 'singleRow' },
  };

  constructor() {
    // Follow the plan from the route: release the previous plan's stores, open the new ones.
    effect((onCleanup) => {
      const plan = this.plan();
      const tasks = this.registry.subscribe<Task>({ plan, type: 'task' });
      this.taskStore.set(tasks.store);
      onCleanup(() => tasks.release());
    });
    effect((onCleanup) => {
      const plan = this.plan();
      const leases = this.registry.subscribe<Lease>({ plan, type: 'lease' });
      this.leaseStore.set(leases.store);
      onCleanup(() => leases.release());
    });
    // Push the rows and the quick filter into the grid once it exists.
    effect(() => {
      const rows = this.rows();
      this.grid?.setGridOption('rowData', rows);
    });
    effect(() => {
      const text = this.filterText();
      this.grid?.setGridOption('quickFilterText', text);
    });
  }

  ngAfterViewInit(): void {
    this.grid = createGrid<TaskRow>(this.host().nativeElement, this.gridOptions);
    this.grid.setGridOption('rowData', this.rows());
    this.grid.setGridOption('quickFilterText', this.filterText());
  }

  ngOnDestroy(): void {
    this.grid?.destroy();
    this.grid = null;
  }

  setFilter(value: string): void {
    this.filterText.set(value);
  }

  /** Applies an inline edit: validates it, sends the merge-patch, and shows what the server refuses. */
  onCellEditRequest(event: CellEditRequestEvent<TaskRow>): void {
    const row = event.data;
    if (row === undefined) {
      return;
    }
    const field = event.colDef.field as EditableField;
    let patch: MergePatch | null;
    try {
      patch = editPatch(field, event.newValue, row.task);
    } catch (error) {
      this.editError.set(`${row.id}: ${(error as Error).message}`);
      return;
    }
    if (patch === null) {
      this.editError.set(null);
      return;
    }
    this.editError.set(null);
    // An inherited task is written through the plan that owns it.
    this.api.patchTask(row.task.plan, row.id, patch).subscribe({
      error: (error: unknown) => this.editError.set(`${row.id}: ${problemDetail(error, `could not change ${field}`)}`),
    });
  }
}

/** The detail of the server's problem document, else a fallback. The error interceptor already shows a toast. */
function problemDetail(error: unknown, fallback: string): string {
  if (error instanceof HttpErrorResponse) {
    const body = error.error as { detail?: unknown; title?: unknown } | null;
    if (typeof body?.detail === 'string' && body.detail !== '') {
      return body.detail;
    }
    if (typeof body?.title === 'string' && body.title !== '') {
      return body.title;
    }
  }
  return fallback;
}

function compareIds(a: string, b: string): number {
  return a.localeCompare(b, undefined, { numeric: true });
}

function compareTimes(a: string, b: string): number {
  return Date.parse(a) - Date.parse(b);
}

function formatTime(value: unknown): string {
  const text = String(value ?? '');
  return Number.isNaN(Date.parse(text)) ? '' : text.slice(0, 16).replace('T', ' ');
}
