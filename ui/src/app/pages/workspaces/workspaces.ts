import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal } from '@angular/core';
import { ColDef } from 'ag-grid-community';
import { API_BASE, Taskrun, Workspace, WorkspacePool } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceStore } from '../../core/informer/resource-store';
import { ROOT_PLAN } from '../../core/plans/plan-tree';
import { LiveGrid } from '../grid/live-grid';
import { PoolRow, TaskrunRow, WorkspaceRow, poolRows, taskrunRows, workspaceRows } from './workspaces.model';

function compareTimes(a: string, b: string): number {
  return (Date.parse(a) || 0) - (Date.parse(b) || 0);
}

function shortTime(value: unknown): string {
  const text = String(value ?? '');
  return Number.isNaN(Date.parse(text)) ? '' : text.slice(0, 19).replace('T', ' ');
}

const WORKSPACE_COLUMNS: ColDef<WorkspaceRow>[] = [
  { field: 'id', headerName: 'Workspace', flex: 2, minWidth: 160, filter: 'agTextColumnFilter', sort: 'asc' },
  { field: 'host', headerName: 'Host', width: 130, filter: 'agTextColumnFilter' },
  { field: 'pool', headerName: 'Pool', width: 130, filter: 'agTextColumnFilter' },
  { field: 'phase', headerName: 'Phase', width: 120, filter: 'agSetColumnFilter' },
  { field: 'readWrite', headerName: 'Read-write run', flex: 1, minWidth: 150, filter: 'agTextColumnFilter' },
  { field: 'readOnly', headerName: 'Read-only runs', width: 130, filter: 'agNumberColumnFilter' },
  { field: 'reuseCount', headerName: 'Reuses', width: 100, filter: 'agNumberColumnFilter' },
  {
    field: 'lastHeartbeat',
    headerName: 'Last heartbeat',
    width: 190,
    comparator: compareTimes,
    valueFormatter: (params) => `${shortTime(params.value)}${params.data?.heartbeatAge ? ` (${params.data.heartbeatAge})` : ''}`,
  },
  { field: 'repository', headerName: 'Repository', flex: 2, minWidth: 180, filter: 'agTextColumnFilter' },
  { field: 'path', headerName: 'Path', flex: 2, minWidth: 160, filter: 'agTextColumnFilter' },
  { field: 'message', headerName: 'Message', flex: 2, minWidth: 160, filter: 'agTextColumnFilter' },
];

const POOL_COLUMNS: ColDef<PoolRow>[] = [
  { field: 'id', headerName: 'Pool', flex: 2, minWidth: 160, filter: 'agTextColumnFilter', sort: 'asc' },
  { field: 'mode', headerName: 'Mode', width: 100, filter: 'agSetColumnFilter' },
  { field: 'min', headerName: 'Min', width: 90, filter: 'agNumberColumnFilter' },
  { field: 'max', headerName: 'Max', width: 90, filter: 'agNumberColumnFilter' },
  { field: 'minIdle', headerName: 'Min idle', width: 110, filter: 'agNumberColumnFilter' },
  { field: 'total', headerName: 'Current', width: 110, filter: 'agNumberColumnFilter' },
  { field: 'idle', headerName: 'Idle', width: 90, filter: 'agNumberColumnFilter' },
  { field: 'busy', headerName: 'Busy', width: 90, filter: 'agNumberColumnFilter' },
  { field: 'broken', headerName: 'Broken', width: 100, filter: 'agNumberColumnFilter' },
  { field: 'other', headerName: 'Other phases', width: 130, filter: 'agNumberColumnFilter' },
  { field: 'repository', headerName: 'Repository', flex: 2, minWidth: 180, filter: 'agTextColumnFilter' },
];

const TASKRUN_COLUMNS: ColDef<TaskrunRow>[] = [
  { field: 'id', headerName: 'Taskrun', flex: 2, minWidth: 160, filter: 'agTextColumnFilter' },
  { field: 'task', headerName: 'Task', width: 160, filter: 'agTextColumnFilter' },
  { field: 'workspace', headerName: 'Workspace', width: 150, filter: 'agTextColumnFilter' },
  { field: 'executor', headerName: 'Executor', width: 110, filter: 'agSetColumnFilter' },
  { field: 'access', headerName: 'Access', width: 110, filter: 'agSetColumnFilter' },
  { field: 'phase', headerName: 'Phase', width: 110, filter: 'agSetColumnFilter' },
  { field: 'exitCode', headerName: 'Exit code', width: 110, filter: 'agTextColumnFilter' },
  { field: 'reason', headerName: 'Reason', width: 130, filter: 'agSetColumnFilter' },
  {
    field: 'durationMs',
    headerName: 'Duration',
    width: 120,
    filter: 'agNumberColumnFilter',
    valueFormatter: (params) => params.data?.duration ?? '',
  },
  { field: 'started', headerName: 'Started', width: 175, comparator: compareTimes, valueFormatter: (p) => shortTime(p.value) },
  { field: 'cost', headerName: 'Model and cost', flex: 2, minWidth: 180, filter: 'agTextColumnFilter' },
  {
    field: 'logs',
    headerName: 'Logs',
    width: 90,
    filter: false,
    sortable: false,
    // Built with DOM calls, not innerHTML: the URL comes from the server.
    cellRenderer: (params: { value?: string }) => {
      if (!params.value) {
        return '';
      }
      const link = document.createElement('a');
      link.href = params.value;
      link.target = '_blank';
      link.rel = 'noopener';
      link.textContent = 'logs';
      return link;
    },
  },
];

/**
 * Workspaces view: the workspaces of the plan, the pools with their current counts, and the taskruns, each in its own
 * grid. The grids come from the workspace, workspace-pool and taskrun informers, so the phases and the runs change
 * live. The plan is the root plan unless the route names one.
 */
@Component({
  selector: 'tp-workspaces',
  imports: [LiveGrid],
  templateUrl: './workspaces.html',
  styleUrl: './workspaces.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Workspaces {
  private readonly registry = inject(InformerRegistry);
  private readonly apiBase = inject(API_BASE);

  readonly plan = input<string>(ROOT_PLAN);

  private readonly workspaceStore = signal<ResourceStore<Workspace> | null>(null);
  private readonly poolStore = signal<ResourceStore<WorkspacePool> | null>(null);
  private readonly taskrunStore = signal<ResourceStore<Taskrun> | null>(null);

  readonly connection = computed(() => this.workspaceStore()?.status() ?? 'idle');
  private readonly workspaces = computed(() => this.workspaceStore()?.items() ?? []);
  private readonly pools = computed(() => this.poolStore()?.items() ?? []);
  private readonly taskruns = computed(() => this.taskrunStore()?.items() ?? []);

  readonly workspaceList = computed(() => workspaceRows(this.workspaces()));
  readonly poolList = computed(() => poolRows(this.pools(), this.workspaces()));
  readonly taskrunList = computed(() => taskrunRows(this.taskruns(), this.apiBase));

  readonly workspaceColumns = WORKSPACE_COLUMNS;
  readonly poolColumns = POOL_COLUMNS;
  readonly taskrunColumns = TASKRUN_COLUMNS;
  readonly workspaceRowId = (row: WorkspaceRow): string => row.id;
  readonly poolRowId = (row: PoolRow): string => row.id;
  readonly taskrunRowId = (row: TaskrunRow): string => `${row.plan}/${row.id}`;

  constructor() {
    effect((onCleanup) => {
      const plan = this.plan();
      const workspaces = this.registry.subscribe<Workspace>({ plan, type: 'workspace' });
      this.workspaceStore.set(workspaces.store);
      onCleanup(() => workspaces.release());
    });
    effect((onCleanup) => {
      const plan = this.plan();
      const pools = this.registry.subscribe<WorkspacePool>({ plan, type: 'workspace-pool' });
      this.poolStore.set(pools.store);
      onCleanup(() => pools.release());
    });
    effect((onCleanup) => {
      const plan = this.plan();
      const taskruns = this.registry.subscribe<Taskrun>({ plan, type: 'taskrun' });
      this.taskrunStore.set(taskruns.store);
      onCleanup(() => taskruns.release());
    });
  }
}
