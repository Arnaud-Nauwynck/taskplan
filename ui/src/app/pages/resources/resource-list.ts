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
import { ActivatedRoute, Router } from '@angular/router';
import { AllCommunityModule, ColDef, GridApi, GridOptions, ModuleRegistry, RowClickedEvent, ValueGetterParams, createGrid, themeQuartz } from 'ag-grid-community';
import { ApiService } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceStore } from '../../core/informer/resource-store';
import { GenericResource, ResourceApi, problemDetail } from './resource-api';
import {
  Rule,
  TypeDefinition,
  canVerb,
  formatCell,
  jsonPathValue,
  parseBody,
  typeDefinitionOf,
  validateAgainstSchema,
} from './resource.model';

ModuleRegistry.registerModules([AllCommunityModule]);

const EMPTY_BODY = '{\n  "id": ""\n}';

/**
 * Grid of one registered type. The columns are the type's printer columns, read with their jsonPath; rows come from
 * the informer, so the grid stays live. A row opens the detail page. Create is offered when the principal may create
 * the type, and the new body is checked against the type's schema before it is sent.
 */
@Component({
  selector: 'tp-resource-list',
  template: `
    <header class="grid-header">
      <h1>{{ type() }}</h1>
      <p>
        Plan
        <code>{{ plan() }}</code>
        <span class="connection" [attr.data-status]="connection()">{{ connection() }}</span>
      </p>
      <label>
        Plan
        <input type="text" [value]="plan()" (change)="setPlan($any($event.target).value)" />
      </label>
      <label class="filter">
        Filter
        <input type="search" placeholder="any column" [value]="filterText()" (input)="filterText.set($any($event.target).value)" />
      </label>
      @if (canCreate()) {
        <button type="button" data-testid="resource-new" (click)="toggleCreate()">New</button>
      }
    </header>

    @if (loadError(); as message) {
      <p class="problem" role="alert">{{ message }}</p>
    } @else if (definition() === null) {
      <p>Loading type…</p>
    } @else if (!canList()) {
      <p class="problem" role="alert">Not allowed to list {{ type() }} in this plan.</p>
    }

    @if (createOpen()) {
      <form class="create" data-testid="resource-create" (submit)="$event.preventDefault(); submitCreate()">
        <label>
          New {{ type() }} (JSON object)
          <textarea rows="8" [value]="createText()" (input)="createText.set($any($event.target).value)"></textarea>
        </label>
        @if (createError(); as message) {
          <p class="problem" role="alert">{{ message }}</p>
        }
        <button type="submit">Create</button>
        <button type="button" (click)="createOpen.set(false)">Cancel</button>
      </form>
    }

    <div class="grid-host" #grid data-testid="resource-grid"></div>
  `,
  styles: `
    :host {
      display: flex;
      flex-direction: column;
      gap: 0.5rem;
      height: 100%;
    }

    .grid-header {
      align-items: center;
      display: flex;
      flex-wrap: wrap;
      gap: 1rem;
    }

    .grid-header h1 {
      margin: 0;
    }

    .grid-header p {
      margin: 0;
    }

    .connection {
      color: #5b6478;
      font-size: 0.85em;
    }

    .problem {
      color: #b42318;
    }

    .create {
      display: flex;
      flex-direction: column;
      gap: 0.5rem;
    }

    .create textarea {
      font-family: ui-monospace, monospace;
      width: 100%;
    }

    .grid-host {
      flex: 1;
      min-height: 14rem;
      width: 100%;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ResourceList implements AfterViewInit, OnDestroy {
  private readonly registry = inject(InformerRegistry);
  private readonly api = inject(ApiService);
  private readonly resources = inject(ResourceApi);
  private readonly router = inject(Router);
  private readonly route = inject(ActivatedRoute);

  /** The registered type to list; bound from the route. */
  readonly type = input.required<string>();
  /** The plan to list in; bound from the `plan` query parameter. */
  readonly plan = input<string>('root');

  private readonly host = viewChild.required<ElementRef<HTMLElement>>('grid');
  private grid: GridApi<GenericResource> | null = null;

  readonly definition = signal<TypeDefinition | null>(null);
  readonly loadError = signal<string | null>(null);
  private readonly rules = signal<Rule[]>([]);
  readonly canList = computed(() => canVerb(this.rules(), 'list', this.type()));
  readonly canCreate = computed(() => canVerb(this.rules(), 'create', this.type()));

  private readonly store = signal<ResourceStore<GenericResource> | null>(null);
  readonly connection = computed(() => this.store()?.status() ?? 'idle');
  private readonly items = computed(() => this.store()?.items() ?? []);
  readonly columnDefs = computed(() => columnDefsOf(this.definition()));

  readonly filterText = signal('');
  readonly createOpen = signal(false);
  readonly createText = signal(EMPTY_BODY);
  readonly createError = signal<string | null>(null);

  readonly gridOptions: GridOptions<GenericResource> = {
    theme: themeQuartz,
    defaultColDef: { sortable: true, resizable: true, filter: true },
    getRowId: (params) => params.data.id,
    animateRows: false,
    rowSelection: { mode: 'singleRow' },
    onRowClicked: (event: RowClickedEvent<GenericResource>) => {
      if (event.data !== undefined) {
        this.openResource(event.data);
      }
    },
  };

  constructor() {
    this.api.whoami().subscribe({
      next: (who) => this.rules.set(Array.isArray(who['rules']) ? (who['rules'] as Rule[]) : []),
      error: () => this.rules.set([]),
    });

    // The type's definition gives the columns and the schema. An unknown type answers 404 and nothing else loads.
    effect((onCleanup) => {
      const type = this.type();
      this.definition.set(null);
      this.loadError.set(null);
      const sub = this.resources.getType(type).subscribe({
        next: (resource) => this.definition.set(typeDefinitionOf(resource)),
        error: (error: unknown) => this.loadError.set(problemDetail(error, `unknown type ${type}`)),
      });
      onCleanup(() => sub.unsubscribe());
    });

    // Follow the plan, the type and the principal's read right: release the old store, open the new one.
    effect((onCleanup) => {
      const plan = this.plan();
      const type = this.type();
      const definition = this.definition();
      const listable = this.canList();
      if (definition === null || !listable) {
        this.store.set(null);
        return;
      }
      const subscription = this.registry.subscribe<GenericResource>({ plan, type });
      this.store.set(subscription.store);
      onCleanup(() => subscription.release());
    });

    effect(() => {
      const rows = this.items();
      this.grid?.setGridOption('rowData', rows);
    });
    effect(() => {
      const columns = this.columnDefs();
      this.grid?.setGridOption('columnDefs', columns);
    });
    effect(() => {
      const text = this.filterText();
      this.grid?.setGridOption('quickFilterText', text);
    });
  }

  ngAfterViewInit(): void {
    this.grid = createGrid<GenericResource>(this.host().nativeElement, this.gridOptions);
    this.grid.setGridOption('columnDefs', this.columnDefs());
    this.grid.setGridOption('rowData', this.items());
    this.grid.setGridOption('quickFilterText', this.filterText());
  }

  ngOnDestroy(): void {
    this.grid?.destroy();
    this.grid = null;
  }

  /** Moves the list to another plan, keeping the type. */
  setPlan(plan: string): void {
    const value = plan.trim();
    if (value !== '') {
      void this.router.navigate([], { relativeTo: this.route, queryParams: { plan: value }, queryParamsHandling: 'merge' });
    }
  }

  toggleCreate(): void {
    this.createOpen.update((open) => !open);
    this.createError.set(null);
  }

  /** Checks the body against the type's schema, then creates the resource and opens it. */
  submitCreate(): void {
    const parsed = parseBody(this.createText());
    if ('error' in parsed) {
      this.createError.set(parsed.error);
      return;
    }
    const errors = validateAgainstSchema(this.definition()?.schema, parsed.value);
    if (errors.length > 0) {
      this.createError.set(errors.join('; '));
      return;
    }
    this.createError.set(null);
    this.resources.create(this.plan(), this.type(), parsed.value).subscribe({
      next: (created) => {
        this.createOpen.set(false);
        this.openResource(created);
      },
      error: (error: unknown) => this.createError.set(problemDetail(error, 'could not create the resource')),
    });
  }

  private openResource(resource: GenericResource): void {
    void this.router.navigate(['/resources', this.type(), resource.id], { queryParams: { plan: this.plan() } });
  }
}

/** One column per printer column; the cell is read with its jsonPath and shown with its type. */
export function columnDefsOf(definition: TypeDefinition | null): ColDef<GenericResource>[] {
  return (definition?.printerColumns ?? []).map((column, index) => ({
    colId: `column-${index}`,
    headerName: column.name,
    valueGetter: (params: ValueGetterParams<GenericResource>) => jsonPathValue(params.data, column.jsonPath),
    valueFormatter: (params) => formatCell(params.value, column.type),
    filter: column.type === 'integer' || column.type === 'number' ? 'agNumberColumnFilter' : 'agTextColumnFilter',
    flex: index === 0 ? 1 : undefined,
    minWidth: 120,
  }));
}
