import type { Taskrun, Workspace, WorkspacePool } from '../../api';
import { formatDuration, heartbeatAge, poolRows, runDurationMs, taskrunRows, workspaceRows } from './workspaces.model';

const NOW = Date.parse('2026-12-22T10:00:00Z');
const API = 'http://server/api/v1';

function workspace(id: string, patch: Partial<Workspace> = {}): Workspace {
  return {
    type: 'workspace',
    plan: 'root',
    id,
    version: 1,
    createdTime: '2026-12-21T10:00:00Z',
    updatedTime: '2026-12-22T09:00:00Z',
    createdBy: '',
    updatedBy: '',
    host: 'host-a',
    path: '/data/ws',
    repository: 'taskplan',
    baseRef: 'main',
    executors: ['shell'],
    phase: 'idle',
    lastHeartbeatTime: '2026-12-22T09:59:30Z',
    ...patch,
  } as Workspace;
}

function pool(id: string, patch: Partial<WorkspacePool> = {}): WorkspacePool {
  return {
    type: 'workspace-pool',
    plan: 'root',
    id,
    version: 1,
    createdTime: '',
    updatedTime: '',
    createdBy: '',
    updatedBy: '',
    template: { repository: 'taskplan', baseRef: 'main' },
    min: 1,
    max: 4,
    ...patch,
  } as WorkspacePool;
}

function taskrun(id: string, patch: Partial<Taskrun> = {}): Taskrun {
  return {
    type: 'taskrun',
    plan: 'root',
    id,
    version: 1,
    createdTime: '',
    updatedTime: '',
    createdBy: '',
    updatedBy: '',
    workspace: 'host-a/taskplan/slot-1',
    executor: 'shell',
    command: 'make test',
    access: 'readWrite',
    phase: 'running',
    ...patch,
  } as Taskrun;
}

describe('workspaceRows', () => {
  it('takes the pool from the pool label and the usage from the usage field', () => {
    const [row] = workspaceRows(
      [
        workspace('host-a/taskplan/slot-1', {
          labels: { pool: 'taskplan', os: 'linux' },
          usage: { readWrite: '2026-12-22:7', readOnly: ['2026-12-22:8', '2026-12-22:9'] },
          reuseCount: 3,
        }),
      ],
      NOW,
    );
    expect(row.pool).toBe('taskplan');
    expect(row.readWrite).toBe('2026-12-22:7');
    expect(row.readOnly).toBe(2);
    expect(row.reuseCount).toBe(3);
    expect(row.heartbeatAge).toBe('30s ago');
  });

  it('leaves the usage empty when nothing holds the workspace', () => {
    const [row] = workspaceRows([workspace('ws', { usage: { readWrite: null, readOnly: [] } })], NOW);
    expect(row.readWrite).toBe('');
    expect(row.readOnly).toBe(0);
    expect(row.pool).toBe('');
  });
});

describe('heartbeatAge', () => {
  it('is empty when there is no heartbeat', () => {
    expect(heartbeatAge(undefined, NOW)).toBe('');
    expect(heartbeatAge('not a time', NOW)).toBe('');
  });
});

describe('poolRows', () => {
  it('counts the workspaces of each pool by phase', () => {
    const [row, empty] = poolRows(
      [pool('taskplan', { minIdle: 1, mode: 'pull' }), pool('docs')],
      [
        workspace('a', { labels: { pool: 'taskplan' }, phase: 'idle' }),
        workspace('b', { labels: { pool: 'taskplan' }, phase: 'busy' }),
        workspace('c', { labels: { pool: 'taskplan' }, phase: 'broken' }),
        workspace('d', { labels: { pool: 'taskplan' }, phase: 'cleaning' }),
        workspace('e', { phase: 'idle' }),
      ],
    );
    expect(row).toMatchObject({ id: 'taskplan', mode: 'pull', min: 1, max: 4, minIdle: 1, total: 4, idle: 1, busy: 1, broken: 1, other: 1 });
    expect(row.repository).toBe('taskplan');
    expect(empty).toMatchObject({ id: 'docs', mode: 'push', minIdle: null, total: 0 });
  });
});

describe('taskrunRows', () => {
  it('uses durationMs when set, else start to end, else start to now', () => {
    expect(runDurationMs(taskrun('r1', { durationMs: 5000 }), NOW)).toBe(5000);
    expect(runDurationMs(taskrun('r2', { startTime: '2026-12-22T09:58:00Z', endTime: '2026-12-22T09:59:05Z' }), NOW)).toBe(65000);
    expect(runDurationMs(taskrun('r3', { startTime: '2026-12-22T09:58:00Z' }), NOW)).toBe(120000);
    expect(runDurationMs(taskrun('r4'), NOW)).toBeNull();
  });

  it('builds the logs link from the output artifact and formats the cost', () => {
    const rows = taskrunRows(
      [
        taskrun('r1', { outputRef: 'log-1', startTime: '2026-12-22T09:00:00Z', exitCode: 0, phase: 'succeeded', model: 'claude', inputTokens: 10, outputTokens: 5, costUsd: 0.0123 }),
        taskrun('r2', { startTime: '2026-12-22T09:30:00Z' }),
      ],
      API,
      NOW,
    );
    expect(rows.map((row) => row.id)).toEqual(['r2', 'r1']);
    const finished = rows[1];
    expect(finished.logs).toBe(`${API}/plans/root/artifact/log-1`);
    expect(finished.exitCode).toBe('0');
    expect(finished.cost).toBe('claude, 10 in / 5 out, $0.0123');
    expect(rows[0].logs).toBe('');
    expect(rows[0].exitCode).toBe('');
  });
});

describe('formatDuration', () => {
  it('formats seconds, minutes and hours', () => {
    expect(formatDuration(42_000)).toBe('42s');
    expect(formatDuration(65_000)).toBe('1m 05s');
    expect(formatDuration(2 * 3_600_000 + 3 * 60_000)).toBe('2h 03m');
  });
});
