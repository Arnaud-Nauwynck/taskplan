import type { Lease, Task } from '../../api';
import {
  claimedTaskIds,
  closeProblems,
  columnOf,
  emptyCloseForm,
  groupByColumn,
  isReady,
  matchesFilter,
  movePatch,
} from './board.model';

function task(id: string, patch: Partial<Task> = {}): Task {
  return { type: 'task', plan: 'root', id, version: 1, title: `Title ${id}`, createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', spec: '', ...patch } as Task;
}

function lease(id: string, patch: Partial<Lease> = {}): Lease {
  return { type: 'lease', plan: 'root', id, version: 1, createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', resourceType: 'task', ...patch } as Lease;
}

describe('board model', () => {
  it('puts a task without status in unstarted', () => {
    expect(columnOf(task('a'))).toBe('unstarted');
    expect(columnOf(task('a', { status: 'started' }))).toBe('started');
  });

  it('groups by column ordered by priority then id', () => {
    const columns = groupByColumn(
      [task('b', { status: 'backlog', priority: 2 }), task('a', { status: 'backlog' }), task('c', { status: 'backlog', priority: 1 })],
      '',
    );
    expect(columns.backlog.map((t) => t.id)).toEqual(['c', 'b', 'a']);
    expect(columns.started).toEqual([]);
  });

  it('filters by id, title or label', () => {
    const t = task('2026-12-22:1', { title: 'Write docs', labels: { area: 'ui' } });
    expect(matchesFilter(t, '')).toBe(true);
    expect(matchesFilter(t, 'docs')).toBe(true);
    expect(matchesFilter(t, '2026-12-22')).toBe(true);
    expect(matchesFilter(t, 'area=ui')).toBe(true);
    expect(matchesFilter(t, 'nope')).toBe(false);
  });

  it('reads ready from the label and claims from live task leases only', () => {
    expect(isReady(task('a', { labels: { ready: 'true' } }))).toBe(true);
    expect(isReady(task('a', { labels: { ready: 'false' } }))).toBe(false);

    const now = Date.parse('2026-12-22T10:00:00Z');
    const ids = claimedTaskIds(
      [
        lease('live', { expireTime: '2026-12-22T11:00:00Z' }),
        lease('forever'),
        lease('expired', { expireTime: '2026-12-22T09:00:00Z' }),
        lease('workspace', { resourceType: 'workspace' }),
      ],
      now,
    );
    expect([...ids].sort()).toEqual(['forever', 'live']);
  });

  it('lists the missing close fields', () => {
    expect(closeProblems(emptyCloseForm())).toEqual(['closeReason', 'outputSummary', 'outputFiles']);
    const duplicate = { closeReason: 'duplicate' as const, duplicateOf: ' ', outputSummary: 'x', outputFiles: 'a.ts' };
    expect(closeProblems(duplicate)).toEqual(['duplicateOf']);
    expect(closeProblems({ closeReason: 'done', duplicateOf: '', outputSummary: 'x', outputFiles: ' \n a.ts\n' })).toEqual([]);
  });

  it('builds a plain status patch for open columns and a close patch for closing ones', () => {
    expect(movePatch('started', null)).toEqual({ status: 'started' });
    expect(
      movePatch('completed', { closeReason: 'done', duplicateOf: '', outputSummary: ' Done ', outputFiles: 'a.ts\n\nb.ts' }),
    ).toEqual({ status: 'completed', closeReason: 'done', outputSummary: 'Done', outputFiles: ['a.ts', 'b.ts'] });
    expect(
      movePatch('canceled', { closeReason: 'duplicate', duplicateOf: 'other', outputSummary: 'dup', outputFiles: 'x' }),
    ).toMatchObject({ status: 'canceled', closeReason: 'duplicate', duplicateOf: 'other' });
  });

  it('refuses a closing move without the close fields', () => {
    expect(() => movePatch('completed', null)).toThrow();
  });
});
