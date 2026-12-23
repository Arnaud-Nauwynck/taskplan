/**
 * Data shapes and pure helpers for the dashboards. Every number comes from the aggregation endpoint
 * (GET /plans/{plan}/{type}?aggregate=count...), never from a list of items.
 */

export const RANGE_DAYS = [7, 30, 90] as const;
export type RangeDays = (typeof RANGE_DAYS)[number];

/** Dates as YYYY-MM-DD, UTC, `to` exclusive (the server's from/to convention). */
export interface DateRange {
  from: string;
  to: string;
}

export interface GroupCount {
  key: Record<string, unknown>;
  count: number;
}

export interface GroupsResponse {
  groups: GroupCount[];
  version: number;
}

export interface BucketCount {
  groupBy: Record<string, unknown>;
  /** The bucket start: a date (YYYY-MM-DD) for day buckets. */
  time: string;
  count: number;
}

export interface BucketsResponse {
  buckets: BucketCount[];
  version: number;
}

/** The query of one aggregation request; unset fields are not sent. */
export interface AggregateQuery {
  plan: string;
  type: string;
  groupBy?: readonly string[];
  bucket?: 'day';
  timeField?: 'createdTime' | 'updatedTime';
  range?: DateRange;
  labelSelector?: string;
  fieldSelector?: string;
}

const DAY_MS = 86_400_000;

function isoDate(time: number): string {
  return new Date(time).toISOString().slice(0, 10);
}

/** The last `days` UTC days up to and including `today`, as a half-open range. */
export function rangeEndingOn(days: RangeDays, today: Date): DateRange {
  const todayStart = Date.UTC(today.getUTCFullYear(), today.getUTCMonth(), today.getUTCDate());
  return { from: isoDate(todayStart - (days - 1) * DAY_MS), to: isoDate(todayStart + DAY_MS) };
}

/** Every day of the range, oldest first, so that series line up and empty days show as zero. */
export function dayLabels(range: DateRange): string[] {
  const labels: string[] = [];
  const end = Date.parse(`${range.to}T00:00:00Z`);
  for (let time = Date.parse(`${range.from}T00:00:00Z`); time < end; time += DAY_MS) {
    labels.push(isoDate(time));
  }
  return labels;
}

/** Query parameters of one aggregation request. */
export function aggregateParams(query: AggregateQuery): Record<string, string> {
  const params: Record<string, string> = { aggregate: 'count' };
  if (query.groupBy && query.groupBy.length > 0) {
    params['groupBy'] = query.groupBy.join(',');
  }
  if (query.bucket) {
    params['bucket'] = query.bucket;
    params['timeField'] = query.timeField ?? 'createdTime';
  }
  if (query.range) {
    params['from'] = query.range.from;
    params['to'] = query.range.to;
  }
  if (query.labelSelector) {
    params['labelSelector'] = query.labelSelector;
  }
  if (query.fieldSelector) {
    params['fieldSelector'] = query.fieldSelector;
  }
  return params;
}

/** The value of one group key as a display string; a missing key is shown as "none". */
export function keyValue(key: Record<string, unknown>, field: string): string {
  const value = key[field];
  return value === undefined || value === null ? 'none' : String(value);
}

/** Total of the counts of all groups: the size of a filtered set when no groupBy was asked. */
export function totalCount(groups: readonly GroupCount[]): number {
  return groups.reduce((sum, group) => sum + group.count, 0);
}

/** Sums the bucket counts per day, zero for days without a bucket. */
export function countsPerDay(buckets: readonly BucketCount[], days: readonly string[]): number[] {
  const byDay = new Map<string, number>();
  for (const bucket of buckets) {
    byDay.set(bucket.time, (byDay.get(bucket.time) ?? 0) + bucket.count);
  }
  return days.map((day) => byDay.get(day) ?? 0);
}

/** One series per value of `field`, each with a count per day. Values are sorted for a stable legend. */
export function seriesPerDay(
  buckets: readonly BucketCount[],
  field: string,
  days: readonly string[],
): Map<string, number[]> {
  const series = new Map<string, number[]>();
  const dayIndex = new Map(days.map((day, index) => [day, index]));
  for (const bucket of buckets) {
    const index = dayIndex.get(bucket.time);
    if (index === undefined) {
      continue;
    }
    const name = keyValue(bucket.groupBy, field);
    let values = series.get(name);
    if (values === undefined) {
      values = days.map(() => 0);
      series.set(name, values);
    }
    values[index] += bucket.count;
  }
  return new Map([...series.entries()].sort(([a], [b]) => a.localeCompare(b)));
}

/** Task status categories as the open and closed series of the open-versus-closed chart. */
export const OPEN_STATUSES: readonly string[] = ['backlog', 'unstarted', 'started'];
export const CLOSED_STATUSES: readonly string[] = ['completed', 'canceled'];

/** Per day: how many tasks were created that are still open and how many are closed. */
export function openClosedPerDay(
  buckets: readonly BucketCount[],
  days: readonly string[],
): { open: number[]; closed: number[] } {
  const open = days.map(() => 0);
  const closed = days.map(() => 0);
  const dayIndex = new Map(days.map((day, index) => [day, index]));
  for (const bucket of buckets) {
    const index = dayIndex.get(bucket.time);
    if (index === undefined) {
      continue;
    }
    const status = keyValue(bucket.groupBy, 'status');
    if (OPEN_STATUSES.includes(status)) {
      open[index] += bucket.count;
    } else if (CLOSED_STATUSES.includes(status)) {
      closed[index] += bucket.count;
    }
  }
  return { open, closed };
}

/** Active claims per holder (principal), largest first. A holder with no claim is not listed. */
export function claimsPerHolder(groups: readonly GroupCount[]): { holder: string; count: number }[] {
  return groups
    .map((group) => ({ holder: keyValue(group.key, 'holder'), count: group.count }))
    .filter((entry) => entry.count > 0)
    .sort((a, b) => b.count - a.count || a.holder.localeCompare(b.holder));
}
