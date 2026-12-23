import type { Comment, Lease, MergePatch, Task, Taskrun } from '../../api';

/** The statuses a task can be set to, in the order the status select lists them. */
export const TASK_STATUSES: readonly NonNullable<Task['status']>[] = ['backlog', 'unstarted', 'started', 'completed', 'canceled'];

/** One record of GET /audit, as far as the activity log shows it. */
export interface AuditRecord {
  revision: number;
  time: string;
  actor: string;
  verb: 'create' | 'replace' | 'patch' | 'delete';
  type: string;
  plan: string;
  id: string;
  patch?: unknown;
}

/** A task another task depends on or that depends on it, with its status for the list. */
export interface TaskLink {
  id: string;
  title: string;
  status: NonNullable<Task['status']>;
  /** False when the task is not in the store (not in this plan, or beyond the list cap). */
  known: boolean;
}

/** The comments of a task, split by kind and kept in the order they were written. */
export interface TaskNotes {
  comments: Comment[];
  context: Comment[];
}

/** The live claim of a task: the lease with an expiry still in the future. */
export interface Claim {
  holder: string | undefined;
  agent: string | undefined;
  /** Remaining time text, or null when the lease never expires. */
  remaining: string | null;
}

/** The status a task is shown with; a task without one is unstarted. */
export function statusOf(task: Task): NonNullable<Task['status']> {
  return task.status ?? 'unstarted';
}

/** Looks a task up by id among the tasks of the store. */
export function findTask(tasks: readonly Task[], id: string): Task | undefined {
  return tasks.find((task) => task.id === id);
}

/** The tasks this task is blocked by, in the order of its blockedBy list. */
export function blockersOf(task: Task, tasks: readonly Task[]): TaskLink[] {
  return (task.blockedBy ?? []).map((id) => link(id, tasks));
}

/** The tasks blocked by this task. */
export function dependantsOf(task: Task, tasks: readonly Task[]): TaskLink[] {
  return tasks.filter((other) => other.id !== task.id && (other.blockedBy ?? []).includes(task.id)).map(linkOf);
}

/** The direct children of a task: the tasks whose parent is this task. */
export function childrenOf(task: Task, tasks: readonly Task[]): TaskLink[] {
  return tasks.filter((other) => other.parent === task.id).map(linkOf);
}

/** Splits the comments of a task into discussion and appended context, each oldest first. */
export function notesOf(comments: readonly Comment[]): TaskNotes {
  const sorted = [...comments].sort((a, b) => a.createdTime.localeCompare(b.createdTime) || a.id.localeCompare(b.id));
  return {
    comments: sorted.filter((comment) => comment.kind !== 'context'),
    context: sorted.filter((comment) => comment.kind === 'context'),
  };
}

/** The live claim of a task at the given instant, or null when no lease holds it. */
export function claimOf(task: Task, leases: readonly Lease[], now: number): Claim | null {
  const lease = leases.find((candidate) => candidate.resourceType === 'task' && candidate.id === task.id);
  if (lease === undefined) {
    return null;
  }
  const expiry = lease.expireTime === undefined ? null : Date.parse(lease.expireTime);
  const expired = expiry !== null && expiry <= now;
  if (expired) {
    return null;
  }
  return {
    holder: lease.holder,
    agent: lease.agent,
    remaining: expiry === null ? null : formatRemaining(expiry - now),
  };
}

/** A duration in the words the lease shows: "2m 05s", "1h 03m", "0s". */
export function formatRemaining(millis: number): string {
  const total = Math.max(0, Math.floor(millis / 1000));
  const hours = Math.floor(total / 3600);
  const minutes = Math.floor((total % 3600) / 60);
  const seconds = total % 60;
  if (hours > 0) {
    return `${hours}h ${pad(minutes)}m`;
  }
  if (minutes > 0) {
    return `${minutes}m ${pad(seconds)}s`;
  }
  return `${seconds}s`;
}

/** The problem with adding a blocker to a task, or null when the blocker can be added. */
export function blockerProblem(task: Task, candidate: string, tasks: readonly Task[]): string | null {
  const id = candidate.trim();
  if (id === '') {
    return 'Enter the id of the blocking task.';
  }
  if (id === task.id) {
    return 'A task cannot block itself.';
  }
  if ((task.blockedBy ?? []).includes(id)) {
    return `${id} already blocks this task.`;
  }
  if (tasks.length > 0 && findTask(tasks, id) === undefined) {
    return `No task ${id} in this plan.`;
  }
  return null;
}

/** The merge patch that adds a blocker to a task. */
export function addBlockerPatch(task: Task, blocker: string): MergePatch {
  return { blockedBy: [...(task.blockedBy ?? []), blocker.trim()] };
}

/** The merge patch that removes a blocker from a task. */
export function removeBlockerPatch(task: Task, blocker: string): MergePatch {
  return { blockedBy: (task.blockedBy ?? []).filter((id) => id !== blocker) };
}

/** The taskruns of one task, newest first. */
export function taskrunsOf(task: Task, taskruns: readonly Taskrun[]): Taskrun[] {
  return taskruns
    .filter((run) => run.task === task.id)
    .sort((a, b) => b.createdTime.localeCompare(a.createdTime) || b.id.localeCompare(a.id));
}

/** The activity of a task, newest first. */
export function activityOf(records: readonly AuditRecord[]): AuditRecord[] {
  return [...records].sort((a, b) => b.revision - a.revision);
}

function link(id: string, tasks: readonly Task[]): TaskLink {
  const found = findTask(tasks, id);
  if (found === undefined) {
    return { id, title: '', status: 'unstarted', known: false };
  }
  return linkOf(found);
}

function linkOf(task: Task): TaskLink {
  return { id: task.id, title: task.title, status: statusOf(task), known: true };
}

function pad(value: number): string {
  return value.toString().padStart(2, '0');
}
