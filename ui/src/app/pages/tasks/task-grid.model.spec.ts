import type { Lease, Task } from '../../api';
import { buildRows, editPatch, formatAge, formatLabels, holdersByTask, labelsPatch, parseLabels, shortId } from './task-grid.model';

function task(id: string, patch: Partial<Task> = {}): Task {
  return { type: 'task', plan: 'root', id, version: 1, title: `Title ${id}`, createdTime: '2026-12-19T10:00:00Z', updatedTime: '2026-12-19T11:30:00Z', createdBy: '', updatedBy: '', spec: '', ...patch } as Task;
}

function lease(id: string, patch: Partial<Lease> = {}): Lease {
  return { type: 'lease', plan: 'root', id, version: 1, resourceType: 'task', createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', ...patch } as Lease;
}

describe('shortId', () => {
  const today = new Date(2026, 11, 19); // 2026-12-19 in local time

  it('shows today as a bare counter', () => {
    expect(shortId('2026-12-19:123', today)).toBe(':123');
  });

  it('shows recent days as d-N', () => {
    expect(shortId('2026-12-18:40', today)).toBe('d-1:40');
    expect(shortId('2026-12-12:7', today)).toBe('d-7:7');
  });

  it('shows older days of the same month as DD and of the same year as MM-DD', () => {
    expect(shortId('2026-12-01:12', new Date(2026, 11, 31))).toBe('01:12');
    expect(shortId('2026-12-05:12', new Date(2026, 11, 31))).toBe('05:12');
    expect(shortId('2026-02-05:12', today)).toBe('02-05:12');
  });

  it('keeps the canonical form for another year', () => {
    expect(shortId('2025-12-05:12', today)).toBe('2025-12-05:12');
  });

  it('returns ids that are not canonical unchanged', () => {
    expect(shortId('my-task', today)).toBe('my-task');
  });
});

describe('holdersByTask', () => {
  const now = Date.parse('2026-12-19T12:00:00Z');

  it('maps task leases to their holder, falling back to the agent', () => {
    const holders = holdersByTask([lease('t1', { holder: 'agent-a' }), lease('t2', { agent: 'agent-b' })], now);
    expect(holders.get('t1')).toBe('agent-a');
    expect(holders.get('t2')).toBe('agent-b');
  });

  it('ignores expired leases and leases on other resource types', () => {
    const holders = holdersByTask(
      [lease('t1', { holder: 'old', expireTime: '2026-12-19T11:00:00Z' }), lease('w1', { resourceType: 'workspace', holder: 'x' })],
      now,
    );
    expect(holders.size).toBe(0);
  });
});

describe('formatAge', () => {
  const now = Date.parse('2026-12-19T12:00:00Z');

  it('shows the largest whole unit', () => {
    expect(formatAge('2026-12-16T12:00:00Z', now)).toBe('3d');
    expect(formatAge('2026-12-19T07:00:00Z', now)).toBe('5h');
    expect(formatAge('2026-12-19T11:48:00Z', now)).toBe('12m');
    expect(formatAge('2026-12-19T11:59:20Z', now)).toBe('40s');
  });

  it('is empty for a missing or invalid time', () => {
    expect(formatAge('', now)).toBe('');
  });
});

describe('labels', () => {
  it('formats labels in key order without the ready label', () => {
    expect(formatLabels({ team: 'web', ready: 'true', area: 'ui' })).toBe('area=ui, team=web');
  });

  it('parses key=value pairs separated by commas', () => {
    expect(parseLabels(' area=ui , team=web ,')).toEqual({ area: 'ui', team: 'web' });
    expect(parseLabels('')).toEqual({});
  });

  it('rejects text that is not key=value and the ready label', () => {
    expect(() => parseLabels('area')).toThrow('key=value');
    expect(() => parseLabels('ready=true')).toThrow('ready');
  });

  it('patches only the changed labels and deletes removed ones with null', () => {
    const current = { area: 'ui', team: 'web', ready: 'true' };
    expect(labelsPatch(current, 'area=ui, team=api, owner=me')).toEqual({ labels: { team: 'api', owner: 'me' } });
    expect(labelsPatch(current, 'area=ui')).toEqual({ labels: { team: null } });
  });

  it('keeps the ready label out of the patch even when it is not in the text', () => {
    expect(labelsPatch({ ready: 'true' }, '')).toBeNull();
  });

  it('returns null when the labels do not change', () => {
    expect(labelsPatch({ area: 'ui' }, 'area=ui')).toBeNull();
  });
});

describe('editPatch', () => {
  it('patches a status that changed and nothing otherwise', () => {
    expect(editPatch('status', 'started', task('t1', { status: 'backlog' }))).toEqual({ status: 'started' });
    expect(editPatch('status', 'started', task('t1', { status: 'started' }))).toBeNull();
    expect(() => editPatch('status', 'done', task('t1'))).toThrow('Unknown status');
  });

  it('treats a missing status as unstarted', () => {
    expect(editPatch('status', 'unstarted', task('t1'))).toBeNull();
  });

  it('patches a priority, clears it with null, and checks it', () => {
    expect(editPatch('priority', 2, task('t1', { priority: 1 }))).toEqual({ priority: 2 });
    expect(editPatch('priority', null, task('t1', { priority: 1 }))).toEqual({ priority: null });
    expect(editPatch('priority', null, task('t1'))).toBeNull();
    expect(() => editPatch('priority', 1.5, task('t1'))).toThrow('whole number');
    expect(() => editPatch('priority', -1, task('t1'))).toThrow('whole number');
  });

  it('patches labels from their text', () => {
    expect(editPatch('labels', 'area=api', task('t1', { labels: { area: 'ui' } }))).toEqual({ labels: { area: 'api' } });
  });
});

describe('buildRows', () => {
  it('builds a row per task with holder, ready flag and labels', () => {
    const now = Date.parse('2026-12-19T12:00:00Z');
    const rows = buildRows(
      [task('t1', { labels: { ready: 'true', area: 'ui' }, priority: 1, kind: 'bug' }), task('t2', { status: 'started' })],
      [lease('t2', { holder: 'agent-a' })],
      now,
    );
    expect(rows[0]).toMatchObject({ id: 't1', status: 'unstarted', priority: 1, kind: 'bug', ready: true, holder: '', labels: 'area=ui' });
    expect(rows[1]).toMatchObject({ id: 't2', status: 'started', priority: null, ready: false, holder: 'agent-a' });
    expect(rows[1].task.id).toBe('t2');
  });
});
