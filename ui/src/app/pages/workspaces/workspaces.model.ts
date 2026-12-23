import type { Taskrun, Workspace, WorkspacePool } from '../../api';
import { formatAge } from '../tasks/task-grid.model';

/** Label that ties a workspace to its pool (see the pool operator). */
export const POOL_LABEL = 'pool';

/** One workspace as a grid row. */
export interface WorkspaceRow {
  id: string;
  host: string;
  pool: string;
  repository: string;
  path: string;
  phase: string;
  /** The run holding the read-write slot, or an empty string. */
  readWrite: string;
  /** Number of read-only runs sharing the workspace. */
  readOnly: number;
  reuseCount: number;
  lastHeartbeat: string;
  /** Age of the last heartbeat, e.g. 12s ago. */
  heartbeatAge: string;
  message: string;
}

/** One pool as a grid row, with the counts of its workspaces by phase. */
export interface PoolRow {
  id: string;
  mode: string;
  repository: string;
  min: number;
  max: number;
  minIdle: number | null;
  /** Workspaces that carry the pool label. */
  total: number;
  idle: number;
  busy: number;
  broken: number;
  /** Workspaces in another phase (provisioning, cleaning, draining). */
  other: number;
}

/** One taskrun as a grid row. */
export interface TaskrunRow {
  id: string;
  plan: string;
  task: string;
  workspace: string;
  executor: string;
  access: string;
  phase: string;
  reason: string;
  exitCode: string;
  started: string;
  durationMs: number | null;
  /** Human form of the duration, e.g. 1m 05s; empty before the run starts. */
  duration: string;
  /** Link to the first log chunk (the artifact that outputRef names), or an empty string. */
  logs: string;
  /** Model and token counts as one text, when the run reports them. */
  cost: string;
}

export function workspaceRows(workspaces: readonly Workspace[], now: number = Date.now()): WorkspaceRow[] {
  return workspaces.map((workspace) => ({
    id: workspace.id,
    host: workspace.host ?? '',
    pool: workspace.labels?.[POOL_LABEL] ?? '',
    repository: workspace.repository ?? '',
    path: workspace.path ?? '',
    phase: workspace.phase ?? '',
    readWrite: workspace.usage?.readWrite ?? '',
    readOnly: workspace.usage?.readOnly?.length ?? 0,
    reuseCount: workspace.reuseCount ?? 0,
    lastHeartbeat: workspace.lastHeartbeatTime ?? '',
    heartbeatAge: heartbeatAge(workspace.lastHeartbeatTime, now),
    message: workspace.message ?? '',
  }));
}

/** Counts of the workspaces of each pool, by phase. Workspaces without the pool label count for no pool. */
export function poolRows(pools: readonly WorkspacePool[], workspaces: readonly Workspace[]): PoolRow[] {
  return pools.map((pool) => {
    const row: PoolRow = {
      id: pool.id,
      mode: pool.mode ?? 'push',
      repository: pool.template?.repository ?? '',
      min: pool.min,
      max: pool.max,
      minIdle: typeof pool.minIdle === 'number' ? pool.minIdle : null,
      total: 0,
      idle: 0,
      busy: 0,
      broken: 0,
      other: 0,
    };
    for (const workspace of workspaces) {
      if (workspace.labels?.[POOL_LABEL] !== pool.id) {
        continue;
      }
      row.total++;
      if (workspace.phase === 'idle') {
        row.idle++;
      } else if (workspace.phase === 'busy') {
        row.busy++;
      } else if (workspace.phase === 'broken') {
        row.broken++;
      } else {
        row.other++;
      }
    }
    return row;
  });
}

/**
 * Taskrun rows, newest first. The URL of the logs is built from the API base; it is empty when the run has no output
 * yet.
 */
export function taskrunRows(taskruns: readonly Taskrun[], apiBase: string, now: number = Date.now()): TaskrunRow[] {
  return taskruns
    .map((run) => {
      const durationMs = runDurationMs(run, now);
      return {
        id: run.id,
        plan: run.plan,
        task: run.task ?? '',
        workspace: run.workspace ?? '',
        executor: run.executor ?? '',
        access: run.access ?? '',
        phase: run.phase ?? '',
        reason: run.reason ?? '',
        exitCode: typeof run.exitCode === 'number' ? String(run.exitCode) : '',
        started: run.startTime ?? '',
        durationMs,
        duration: durationMs === null ? '' : formatDuration(durationMs),
        logs: run.outputRef ? `${apiBase}/plans/${encodeURIComponent(run.plan)}/artifact/${encodeURIComponent(run.outputRef)}` : '',
        cost: costText(run),
      };
    })
    .sort((a, b) => (Date.parse(b.started) || 0) - (Date.parse(a.started) || 0));
}

/** Time since the last heartbeat, e.g. 12s ago; empty when the workspace never sent one. */
export function heartbeatAge(time: string | undefined, now: number = Date.now()): string {
  if (time === undefined || Number.isNaN(Date.parse(time))) {
    return '';
  }
  return `${formatAge(time, now)} ago`;
}

/** Duration of a run: its durationMs, else from start to end (or to now while it runs); null before it starts. */
export function runDurationMs(run: Taskrun, now: number = Date.now()): number | null {
  if (typeof run.durationMs === 'number') {
    return run.durationMs;
  }
  const start = Date.parse(run.startTime ?? '');
  if (Number.isNaN(start)) {
    return null;
  }
  const end = run.endTime === undefined ? now : Date.parse(run.endTime);
  return Number.isNaN(end) ? null : Math.max(0, end - start);
}

/** A duration as 42s, 1m 05s or 2h 03m. */
export function formatDuration(ms: number): string {
  const seconds = Math.max(0, Math.floor(ms / 1000));
  if (seconds < 60) {
    return `${seconds}s`;
  }
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) {
    return `${minutes}m ${String(seconds % 60).padStart(2, '0')}s`;
  }
  const hours = Math.floor(minutes / 60);
  return `${hours}h ${String(minutes % 60).padStart(2, '0')}m`;
}

function costText(run: Taskrun): string {
  const parts: string[] = [];
  if (run.model) {
    parts.push(run.model);
  }
  if (typeof run.inputTokens === 'number' || typeof run.outputTokens === 'number') {
    parts.push(`${run.inputTokens ?? 0} in / ${run.outputTokens ?? 0} out`);
  }
  if (typeof run.costUsd === 'number') {
    parts.push(`$${run.costUsd.toFixed(4)}`);
  }
  return parts.join(', ');
}
