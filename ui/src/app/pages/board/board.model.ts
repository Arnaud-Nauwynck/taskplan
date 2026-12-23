import type { Lease, MergePatch, Task } from '../../api';

/** The status categories, in column order. v1 has no custom status names. */
export const STATUS_COLUMNS = ['backlog', 'unstarted', 'started', 'completed', 'canceled'] as const;
export type StatusColumn = (typeof STATUS_COLUMNS)[number];

/** Moving a card into one of these needs the close dialog: the admission hooks require the close fields. */
export const CLOSING_COLUMNS: readonly StatusColumn[] = ['completed', 'canceled'];

export const COLUMN_TITLES: Record<StatusColumn, string> = {
  backlog: 'Backlog',
  unstarted: 'Unstarted',
  started: 'Started',
  completed: 'Completed',
  canceled: 'Canceled',
};

export type CloseReason = 'done' | 'wontdo' | 'duplicate';

/** The fields the close dialog collects. */
export interface CloseForm {
  closeReason: CloseReason | null;
  duplicateOf: string;
  outputSummary: string;
  /** One file per line. */
  outputFiles: string;
}

export function emptyCloseForm(): CloseForm {
  return { closeReason: null, duplicateOf: '', outputSummary: '', outputFiles: '' };
}

/** The column a task sits in; a task without a known status counts as unstarted (the type's default). */
export function columnOf(task: Task): StatusColumn {
  const status = task.status ?? 'unstarted';
  return (STATUS_COLUMNS as readonly string[]).includes(status) ? (status as StatusColumn) : 'unstarted';
}

/** Whether a task matches the filter text: its id, title or a label, case-insensitively. Blank matches all. */
export function matchesFilter(task: Task, text: string): boolean {
  const needle = text.trim().toLowerCase();
  if (needle === '') {
    return true;
  }
  const labels = Object.entries(task.labels ?? {}).map(([key, value]) => `${key}=${value}`);
  return [task.id, task.title, ...labels].some((value) => value.toLowerCase().includes(needle));
}

/** Groups the filtered tasks by column; each column is ordered by priority (lower first, unset last), then id. */
export function groupByColumn(tasks: readonly Task[], filterText: string): Record<StatusColumn, Task[]> {
  const columns = Object.fromEntries(STATUS_COLUMNS.map((column) => [column, [] as Task[]])) as Record<
    StatusColumn,
    Task[]
  >;
  for (const task of tasks) {
    if (matchesFilter(task, filterText)) {
      columns[columnOf(task)].push(task);
    }
  }
  for (const column of STATUS_COLUMNS) {
    columns[column].sort(byPriority);
  }
  return columns;
}

function byPriority(a: Task, b: Task): number {
  const pa = typeof a.priority === 'number' ? a.priority : Number.POSITIVE_INFINITY;
  const pb = typeof b.priority === 'number' ? b.priority : Number.POSITIVE_INFINITY;
  if (pa !== pb) {
    return pa < pb ? -1 : 1;
  }
  return a.id.localeCompare(b.id);
}

/** A task is ready when the ready operator has set labels.ready=true. */
export function isReady(task: Task): boolean {
  return task.labels?.['ready'] === 'true';
}

/** Ids of the tasks with a live claim: a task lease whose expireTime has not passed. */
export function claimedTaskIds(leases: readonly Lease[], now: number = Date.now()): Set<string> {
  const ids = new Set<string>();
  for (const lease of leases) {
    if (lease.resourceType !== 'task') {
      continue;
    }
    if (lease.expireTime !== undefined && Date.parse(lease.expireTime) <= now) {
      continue;
    }
    ids.add(lease.id);
  }
  return ids;
}

/** The names of the close fields still missing or inconsistent; empty when the close can be sent. */
export function closeProblems(form: CloseForm): string[] {
  const problems: string[] = [];
  if (form.closeReason === null) {
    problems.push('closeReason');
  }
  if (form.closeReason === 'duplicate' && form.duplicateOf.trim() === '') {
    problems.push('duplicateOf');
  }
  if (form.outputSummary.trim() === '') {
    problems.push('outputSummary');
  }
  if (parseFiles(form.outputFiles).length === 0) {
    problems.push('outputFiles');
  }
  return problems;
}

/** The merge patch that moves a task to a column; closing columns carry the close fields. */
export function movePatch(target: StatusColumn, form: CloseForm | null): MergePatch {
  if (!CLOSING_COLUMNS.includes(target)) {
    return { status: target };
  }
  if (form === null) {
    throw new Error(`moving to ${target} needs the close fields`);
  }
  const patch: MergePatch = {
    status: target,
    closeReason: form.closeReason,
    outputSummary: form.outputSummary.trim(),
    outputFiles: parseFiles(form.outputFiles),
  };
  if (form.closeReason === 'duplicate') {
    patch['duplicateOf'] = form.duplicateOf.trim();
  }
  return patch;
}

export function parseFiles(text: string): string[] {
  return text
    .split('\n')
    .map((line) => line.trim())
    .filter((line) => line !== '');
}
