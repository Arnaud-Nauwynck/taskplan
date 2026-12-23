import type { Comment, Lease, Task, Taskrun } from '../../api';
import {
  activityOf,
  addBlockerPatch,
  blockerProblem,
  blockersOf,
  childrenOf,
  claimOf,
  dependantsOf,
  formatRemaining,
  notesOf,
  removeBlockerPatch,
  taskrunsOf,
} from './task-detail.model';

function task(id: string, patch: Partial<Task> = {}): Task {
  return { type: 'task', plan: 'root', id, version: 1, title: `Title ${id}`, createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', spec: '', ...patch } as Task;
}

function lease(id: string, patch: Partial<Lease> = {}): Lease {
  return { type: 'lease', plan: 'root', id, version: 1, createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', resourceType: 'task', ...patch } as Lease;
}

function comment(id: string, patch: Partial<Comment> = {}): Comment {
  return { type: 'comment', plan: 'root', id, version: 1, createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', task: 't', body: 'b', ...patch } as Comment;
}

describe('task detail model', () => {
  const now = Date.parse('2026-12-22T10:00:00Z');

  it('lists blockers in their order, with the status of known tasks and none for unknown ones', () => {
    const t = task('a', { blockedBy: ['c', 'gone', 'b'] });
    const tasks = [task('b', { status: 'completed' }), task('c', { status: 'started' }), t];
    expect(blockersOf(t, tasks)).toEqual([
      { id: 'c', title: 'Title c', status: 'started', known: true },
      { id: 'gone', title: '', status: 'unstarted', known: false },
      { id: 'b', title: 'Title b', status: 'completed', known: true },
    ]);
  });

  it('finds the tasks that wait for this one, and the children', () => {
    const a = task('a');
    const tasks = [a, task('b', { blockedBy: ['a'] }), task('c', { blockedBy: ['x'] }), task('d', { parent: 'a' })];
    expect(dependantsOf(a, tasks).map((link) => link.id)).toEqual(['b']);
    expect(childrenOf(a, tasks).map((link) => link.id)).toEqual(['d']);
  });

  it('splits comments from appended context, oldest first', () => {
    const notes = notesOf([
      comment('2', { createdTime: '2026-12-22T10:02:00Z' }),
      comment('c1', { createdTime: '2026-12-22T10:01:00Z', kind: 'context' }),
      comment('1', { createdTime: '2026-12-22T10:00:00Z', kind: 'comment' }),
    ]);
    expect(notes.comments.map((c) => c.id)).toEqual(['1', '2']);
    expect(notes.context.map((c) => c.id)).toEqual(['c1']);
  });

  it('reads the live claim of a task and its countdown', () => {
    const t = task('a');
    const leases = [lease('a', { holder: 'agent-1', agent: 'claude', expireTime: '2026-12-22T10:02:05Z' })];
    expect(claimOf(t, leases, now)).toEqual({ holder: 'agent-1', agent: 'claude', remaining: '2m 05s' });
  });

  it('has no claim when the lease expired or belongs to another resource', () => {
    const t = task('a');
    expect(claimOf(t, [lease('a', { expireTime: '2026-12-22T09:59:00Z' })], now)).toBeNull();
    expect(claimOf(t, [lease('a', { resourceType: 'workspace' })], now)).toBeNull();
    expect(claimOf(t, [], now)).toBeNull();
  });

  it('shows a claim without expiry as having no remaining time', () => {
    expect(claimOf(task('a'), [lease('a', { holder: 'h' })], now)).toEqual({ holder: 'h', agent: undefined, remaining: null });
  });

  it('formats remaining time in seconds, minutes and hours', () => {
    expect(formatRemaining(0)).toBe('0s');
    expect(formatRemaining(65_400)).toBe('1m 05s');
    expect(formatRemaining(3_720_000)).toBe('1h 02m');
    expect(formatRemaining(-5_000)).toBe('0s');
  });

  it('refuses a blocker that is empty, the task itself, already there or unknown', () => {
    const t = task('a', { blockedBy: ['b'] });
    const tasks = [t, task('b'), task('c')];
    expect(blockerProblem(t, '  ', tasks)).toMatch(/Enter/);
    expect(blockerProblem(t, 'a', tasks)).toMatch(/itself/);
    expect(blockerProblem(t, 'b', tasks)).toMatch(/already/);
    expect(blockerProblem(t, 'zz', tasks)).toMatch(/No task zz/);
    expect(blockerProblem(t, 'c', tasks)).toBeNull();
  });

  it('builds the blocker patches as full lists', () => {
    const t = task('a', { blockedBy: ['b'] });
    expect(addBlockerPatch(t, ' c ')).toEqual({ blockedBy: ['b', 'c'] });
    expect(removeBlockerPatch(t, 'b')).toEqual({ blockedBy: [] });
    expect(addBlockerPatch(task('x'), 'c')).toEqual({ blockedBy: ['c'] });
  });

  it('keeps the taskruns of the task newest first', () => {
    const run = (id: string, patch: Partial<Taskrun>) => ({ type: 'taskrun', plan: 'root', id, version: 1, createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', workspace: 'w', executor: 'shell', command: '', access: 'readOnly', phase: 'running', ...patch }) as Taskrun;
    const runs = taskrunsOf(task('a'), [
      run('r1', { task: 'a', createdTime: '2026-12-22T10:00:00Z' }),
      run('r2', { task: 'b', createdTime: '2026-12-22T10:05:00Z' }),
      run('r3', { task: 'a', createdTime: '2026-12-22T10:09:00Z' }),
    ]);
    expect(runs.map((r) => r.id)).toEqual(['r3', 'r1']);
  });

  it('orders the activity newest first', () => {
    const record = (revision: number) => ({ revision, time: '', actor: '', verb: 'patch' as const, type: 'task', plan: 'root', id: 'a' });
    expect(activityOf([record(1), record(3), record(2)]).map((r) => r.revision)).toEqual([3, 2, 1]);
  });
});
