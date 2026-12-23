import type { Lease, MergePatch, Task } from '../../api';
import { STATUS_COLUMNS } from '../board/board.model';

/** One grid row: a task with the values the columns show, computed from the task and the live leases. */
export interface TaskRow {
  /** Canonical id; the grid's row id, and the id sent to the API. */
  id: string;
  shortId: string;
  title: string;
  status: string;
  priority: number | null;
  kind: string;
  ready: boolean;
  /** The lease holder of a live claim on the task, or an empty string. Read-only in the grid. */
  holder: string;
  /** The labels as `key=value` pairs, separated by commas. The ready label has its own column and is left out. */
  labels: string;
  created: string;
  updated: string;
  task: Task;
}

/** The columns that accept an inline edit; each one maps to a merge-patch field. */
export type EditableField = 'status' | 'priority' | 'labels';

const CANONICAL_ID = /^(\d{4})-(\d{2})-(\d{2}):(\d+)$/;
const DAY_MS = 86_400_000;
const READY_LABEL = 'ready';
/** Recent days show as d-N:n; older days of the same month as DD:n, of the same year as MM-DD:n. */
const RECENT_DAYS = 14;

/**
 * The short display form of a canonical id, as the PRD id table gives it, relative to today (the browser's date).
 * Ids that have no short form (another year, or not canonical) are returned unchanged.
 */
export function shortId(id: string, today: Date = new Date()): string {
  const match = CANONICAL_ID.exec(id);
  if (match === null) {
    return id;
  }
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  const counter = Number(match[4]);
  const idDay = Date.UTC(year, month - 1, day);
  const todayDay = Date.UTC(today.getFullYear(), today.getMonth(), today.getDate());
  const daysAgo = Math.round((todayDay - idDay) / DAY_MS);
  if (daysAgo === 0) {
    return `:${counter}`;
  }
  if (daysAgo < 0) {
    return id;
  }
  if (daysAgo <= RECENT_DAYS) {
    return `d-${daysAgo}:${counter}`;
  }
  const dd = match[3];
  const mm = match[2];
  if (year === today.getFullYear() && month === today.getMonth() + 1) {
    return `${dd}:${counter}`;
  }
  if (year === today.getFullYear()) {
    return `${mm}-${dd}:${counter}`;
  }
  return id;
}

/** Holder of each task with a live lease: the lease's holder, or its agent when no holder is set. */
export function holdersByTask(leases: readonly Lease[], now: number = Date.now()): Map<string, string> {
  const holders = new Map<string, string>();
  for (const lease of leases) {
    if (lease.resourceType !== 'task') {
      continue;
    }
    if (lease.expireTime !== undefined && Date.parse(lease.expireTime) <= now) {
      continue;
    }
    holders.set(lease.id, lease.holder ?? lease.agent ?? '');
  }
  return holders;
}

/** Age since creation as a compact duration: 3d, 5h, 12m or 40s. */
export function formatAge(createdTime: string, now: number = Date.now()): string {
  const created = Date.parse(createdTime);
  if (Number.isNaN(created)) {
    return '';
  }
  const seconds = Math.max(0, Math.floor((now - created) / 1000));
  if (seconds >= 86_400) {
    return `${Math.floor(seconds / 86_400)}d`;
  }
  if (seconds >= 3600) {
    return `${Math.floor(seconds / 3600)}h`;
  }
  if (seconds >= 60) {
    return `${Math.floor(seconds / 60)}m`;
  }
  return `${seconds}s`;
}

/** Labels as shown in the grid: `key=value` pairs in key order, without the ready label. */
export function formatLabels(labels: Record<string, string> | undefined): string {
  return Object.keys(labels ?? {})
    .filter((key) => key !== READY_LABEL)
    .sort()
    .map((key) => `${key}=${labels?.[key] ?? ''}`)
    .join(', ');
}

/** Builds the grid rows from the task store and the lease store. */
export function buildRows(tasks: readonly Task[], leases: readonly Lease[], now: number = Date.now()): TaskRow[] {
  const holders = holdersByTask(leases, now);
  const today = new Date(now);
  return tasks.map((task) => ({
    id: task.id,
    shortId: shortId(task.id, today),
    title: task.title,
    status: task.status ?? 'unstarted',
    priority: typeof task.priority === 'number' ? task.priority : null,
    kind: task.kind ?? '',
    ready: task.labels?.[READY_LABEL] === 'true',
    holder: holders.get(task.id) ?? '',
    labels: formatLabels(task.labels),
    created: task.createdTime,
    updated: task.updatedTime,
    task,
  }));
}

/** Parses the labels text of the grid: `key=value` pairs separated by commas. Blank text means no labels. */
export function parseLabels(text: string): Record<string, string> {
  const labels: Record<string, string> = {};
  for (const part of text.split(',')) {
    const pair = part.trim();
    if (pair === '') {
      continue;
    }
    const match = /^([^=\s]+)=(.+)$/.exec(pair);
    if (match === null) {
      throw new Error(`Label "${pair}" must be written key=value`);
    }
    if (match[1] === READY_LABEL) {
      throw new Error('The ready label is set by the ready operator, not by hand');
    }
    labels[match[1]] = match[2].trim();
  }
  return labels;
}

/**
 * The merge-patch for the labels text. Labels that are removed are sent as null (merge-patch deletes them); the
 * ready label is never touched. Returns null when nothing changes.
 */
export function labelsPatch(current: Record<string, string> | undefined, text: string): MergePatch | null {
  const wanted = parseLabels(text);
  const patch: Record<string, string | null> = {};
  for (const key of Object.keys(current ?? {})) {
    if (key !== READY_LABEL && !(key in wanted)) {
      patch[key] = null;
    }
  }
  for (const [key, value] of Object.entries(wanted)) {
    if (current?.[key] !== value) {
      patch[key] = value;
    }
  }
  if (Object.keys(patch).length === 0) {
    return null;
  }
  return { labels: patch };
}

/**
 * The merge-patch for one inline edit, or null when the value is the current one. Throws with the reason when the
 * value is not allowed, so the grid can show it without calling the API.
 */
export function editPatch(field: EditableField, value: unknown, task: Task): MergePatch | null {
  if (field === 'status') {
    const status = String(value ?? '');
    if (!(STATUS_COLUMNS as readonly string[]).includes(status)) {
      throw new Error(`Unknown status "${status}"`);
    }
    return status === (task.status ?? 'unstarted') ? null : { status };
  }
  if (field === 'priority') {
    if (value === null || value === undefined || value === '') {
      return task.priority === undefined ? null : { priority: null };
    }
    const priority = typeof value === 'number' ? value : Number(String(value).trim());
    if (!Number.isInteger(priority) || priority < 0) {
      throw new Error('Priority must be a whole number, 0 or more');
    }
    return priority === task.priority ? null : { priority };
  }
  return labelsPatch(task.labels, String(value ?? ''));
}
