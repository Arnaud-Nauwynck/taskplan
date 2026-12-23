import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal } from '@angular/core';
import { ColDef } from 'ag-grid-community';
import { Lease } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceStore } from '../../core/informer/resource-store';
import { ROOT_PLAN } from '../../core/plans/plan-tree';
import { LiveGrid } from '../grid/live-grid';
import { AgentRow, ClaimRow, agentRows, claimRows } from './agents.model';

function compareTimes(a: string, b: string): number {
  return (Date.parse(a) || 0) - (Date.parse(b) || 0);
}

function shortTime(value: unknown): string {
  const text = String(value ?? '');
  return Number.isNaN(Date.parse(text)) ? '' : text.slice(0, 19).replace('T', ' ');
}

const AGENT_COLUMNS: ColDef<AgentRow>[] = [
  { field: 'agent', headerName: 'Agent', flex: 2, minWidth: 160, filter: 'agTextColumnFilter', sort: 'asc' },
  { field: 'activeClaims', headerName: 'Active claims', width: 130, filter: 'agNumberColumnFilter' },
  { field: 'expiredClaims', headerName: 'Expired leases', width: 140, filter: 'agNumberColumnFilter' },
  { field: 'claimed', headerName: 'Claimed tasks', flex: 3, minWidth: 180, filter: 'agTextColumnFilter' },
  { field: 'holder', headerName: 'Holder', flex: 1, minWidth: 120, filter: 'agTextColumnFilter' },
  {
    field: 'lastRenew',
    headerName: 'Last renewal',
    width: 200,
    comparator: compareTimes,
    valueFormatter: (params) => `${shortTime(params.value)}${params.data?.renewAge ? ` (${params.data.renewAge})` : ''}`,
  },
];

const CLAIM_COLUMNS: ColDef<ClaimRow>[] = [
  { field: 'id', headerName: 'Task', width: 180, filter: 'agTextColumnFilter', sort: 'asc' },
  { field: 'state', headerName: 'State', width: 110, filter: 'agSetColumnFilter' },
  { field: 'agent', headerName: 'Agent', flex: 1, minWidth: 140, filter: 'agTextColumnFilter' },
  { field: 'holder', headerName: 'Holder', flex: 1, minWidth: 120, filter: 'agTextColumnFilter' },
  { field: 'workspace', headerName: 'Workspace', width: 150, filter: 'agTextColumnFilter' },
  { field: 'acquired', headerName: 'Acquired', width: 175, comparator: compareTimes, valueFormatter: (p) => shortTime(p.value) },
  { field: 'renewed', headerName: 'Renewed', width: 175, comparator: compareTimes, valueFormatter: (p) => shortTime(p.value) },
  { field: 'ttl', headerName: 'TTL', width: 90 },
  { field: 'expires', headerName: 'Expires', width: 175, comparator: compareTimes, valueFormatter: (p) => shortTime(p.value) },
];

/**
 * Agents view: the agents that hold claims, their active claims and expired leases, and every claim (task lease)
 * below them. Both grids come from the lease informer, so they stay live without refetching. The plan is the root
 * plan unless the route names one.
 */
@Component({
  selector: 'tp-agents',
  imports: [LiveGrid],
  templateUrl: './agents.html',
  styleUrl: './agents.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Agents {
  private readonly registry = inject(InformerRegistry);

  readonly plan = input<string>(ROOT_PLAN);

  private readonly leaseStore = signal<ResourceStore<Lease> | null>(null);
  readonly connection = computed(() => this.leaseStore()?.status() ?? 'idle');
  private readonly leases = computed(() => this.leaseStore()?.items() ?? []);
  /** Refreshed with the leases; expiry is compared against the time of the last change. */
  readonly agents = computed(() => agentRows(this.leases()));
  readonly claims = computed(() => claimRows(this.leases()));

  readonly agentColumns = AGENT_COLUMNS;
  readonly claimColumns = CLAIM_COLUMNS;
  readonly agentRowId = (row: AgentRow): string => row.agent;
  readonly claimRowId = (row: ClaimRow): string => row.id;

  constructor() {
    effect((onCleanup) => {
      const leases = this.registry.subscribe<Lease>({ plan: this.plan(), type: 'lease' });
      this.leaseStore.set(leases.store);
      onCleanup(() => leases.release());
    });
  }
}
