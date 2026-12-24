import { DatePipe } from '@angular/common';
import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, inject, signal } from '@angular/core';
import { NgxEchartsDirective, provideEchartsCore } from 'ngx-echarts';
import { forkJoin } from 'rxjs';
import { ApiService } from '../../api';
import { EVENT_SOURCE_FACTORY, WatchSource } from '../../core/informer/event-source';
import { PlanStore } from '../../core/plans/plan-store';
import { claimsOption, openClosedOption, runOutcomesOption, throughputOption } from './dashboard.charts';
import { DashboardData } from './dashboard.data';
import {
  CLOSED_STATUSES,
  OPEN_STATUSES,
  RANGE_DAYS,
  RangeDays,
  claimsPerHolder,
  countsPerDay,
  dayLabels,
  openClosedPerDay,
  rangeEndingOn,
  seriesPerDay,
  totalCount,
} from './dashboard.model';
import { echarts } from './echarts-core';

/** Changes of the watched types wait this long, so a burst of writes refetches once. */
export const REFRESH_DEBOUNCE_MS = 500;

/** The numbers shown on one load of the dashboards. */
interface Snapshot {
  days: string[];
  completed: number[];
  completedTotal: number;
  open: number[];
  closed: number[];
  runs: Map<string, number[]>;
  runsTotal: number;
  readyTotal: number;
  claims: { holder: string; count: number }[];
  claimsTotal: number;
  /** List revisions of the three watched types, from the same responses. */
  versions: { task: number; lease: number; taskrun: number };
  loadedAt: Date;
}

/**
 * Dashboards of one plan, drawn from aggregation endpoints only: no item of any type is listed. The charts refetch
 * when a watch on tasks, leases or task runs reports a change, debounced. Claim duration, run duration, tokens and
 * cost are not here: the aggregation endpoint counts only (sum and average are not built).
 */
@Component({
  selector: 'tp-dashboards',
  imports: [DatePipe, NgxEchartsDirective],
  providers: [provideEchartsCore({ echarts })],
  templateUrl: './dashboards.html',
  styleUrl: './dashboards.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Dashboards implements OnInit {
  private readonly api = inject(ApiService);
  private readonly data = inject(DashboardData);
  private readonly openEventSource = inject(EVENT_SOURCE_FACTORY);
  readonly planStore = inject(PlanStore);

  readonly rangeOptions = RANGE_DAYS;
  readonly plan = signal('root');
  readonly range = signal<RangeDays>(30);
  readonly snapshot = signal<Snapshot | null>(null);
  readonly loading = signal(false);
  readonly error = signal<string | null>(null);

  readonly completedTotal = computed(() => this.snapshot()?.completedTotal ?? 0);
  readonly readyTotal = computed(() => this.snapshot()?.readyTotal ?? 0);
  readonly claimsTotal = computed(() => this.snapshot()?.claimsTotal ?? 0);
  readonly runsTotal = computed(() => this.snapshot()?.runsTotal ?? 0);
  readonly hasClaims = computed(() => (this.snapshot()?.claims.length ?? 0) > 0);

  /** The chart options of the current snapshot; null until the first load. */
  readonly charts = computed(() => {
    const snapshot = this.snapshot();
    if (snapshot === null) {
      return null;
    }
    return {
      throughput: throughputOption(snapshot.days, snapshot.completed),
      openClosed: openClosedOption(snapshot.days, snapshot.open, snapshot.closed),
      runs: runOutcomesOption(snapshot.days, snapshot.runs),
      claims: claimsOption(snapshot.claims),
    };
  });

  readonly openStatuses = OPEN_STATUSES.join(', ');
  readonly closedStatuses = CLOSED_STATUSES.join(', ');

  /** Increases on every load, so that a slow response for an old plan or range is dropped. */
  private generation = 0;
  private refreshTimer: ReturnType<typeof setTimeout> | null = null;
  private sources: WatchSource[] = [];

  constructor() {
    inject(DestroyRef).onDestroy(() => {
      this.generation++;
      this.clearTimer();
      this.closeWatches();
    });
  }

  ngOnInit(): void {
    this.refresh();
  }

  setPlan(plan: string): void {
    const trimmed = plan.trim();
    if (trimmed === '' || trimmed === this.plan()) {
      return;
    }
    this.plan.set(trimmed);
    this.refresh();
  }

  setRange(days: RangeDays): void {
    if (days === this.range()) {
      return;
    }
    this.range.set(days);
    this.refresh();
  }

  /** Loads every number of the dashboards in one round of aggregation requests, then watches for changes. */
  refresh(): void {
    const plan = this.plan();
    const range = rangeEndingOn(this.range(), new Date());
    const days = dayLabels(range);
    const generation = ++this.generation;
    this.loading.set(true);
    this.error.set(null);

    forkJoin({
      completed: this.data.aggregateBuckets({ plan, type: 'task', bucket: 'day', timeField: 'updatedTime', range, fieldSelector: 'status=completed' }),
      created: this.data.aggregateBuckets({ plan, type: 'task', bucket: 'day', timeField: 'createdTime', range, groupBy: ['status'] }),
      ready: this.data.aggregateGroups({ plan, type: 'task', labelSelector: 'ready=true' }),
      claims: this.data.aggregateGroups({ plan, type: 'lease', groupBy: ['holder'], fieldSelector: 'resourceType=task' }),
      runs: this.data.aggregateBuckets({ plan, type: 'taskrun', bucket: 'day', timeField: 'createdTime', range, groupBy: ['phase'] }),
    }).subscribe({
      next: (responses) => {
        if (generation !== this.generation) {
          return;
        }
        const openClosed = openClosedPerDay(responses.created.buckets, days);
        const claims = claimsPerHolder(responses.claims.groups);
        const runs = seriesPerDay(responses.runs.buckets, 'phase', days);
        const completed = countsPerDay(responses.completed.buckets, days);
        const snapshot: Snapshot = {
          days,
          completed,
          completedTotal: completed.reduce((sum, count) => sum + count, 0),
          open: openClosed.open,
          closed: openClosed.closed,
          runs,
          runsTotal: [...runs.values()].reduce((sum, values) => sum + values.reduce((a, b) => a + b, 0), 0),
          readyTotal: totalCount(responses.ready.groups),
          claims,
          claimsTotal: totalCount(responses.claims.groups),
          versions: {
            task: responses.completed.version,
            lease: responses.claims.version,
            taskrun: responses.runs.version,
          },
          loadedAt: new Date(),
        };
        this.snapshot.set(snapshot);
        this.loading.set(false);
        this.watch(plan, snapshot.versions);
      },
      error: () => {
        if (generation !== this.generation) {
          return;
        }
        this.loading.set(false);
        this.error.set(`Could not load the dashboards of plan ${plan}.`);
      },
    });
  }

  /** Watches the three types from the revision of the load: any change schedules one refetch. */
  private watch(plan: string, versions: Snapshot['versions']): void {
    this.closeWatches();
    const urls = [
      this.api.listTasksWatchUrl(plan, { sinceVersion: versions.task }),
      this.api.listLeasesWatchUrl(plan, { sinceVersion: versions.lease }),
      this.api.listTaskrunsWatchUrl(plan, { sinceVersion: versions.taskrun }),
    ];
    for (const url of urls) {
      const source = this.openEventSource(url);
      for (const name of ['ADDED', 'MODIFIED', 'DELETED']) {
        source.addEventListener(name, () => this.scheduleRefresh());
      }
      this.sources.push(source);
    }
  }

  private scheduleRefresh(): void {
    this.clearTimer();
    this.refreshTimer = setTimeout(() => {
      this.refreshTimer = null;
      this.refresh();
    }, REFRESH_DEBOUNCE_MS);
  }

  private clearTimer(): void {
    if (this.refreshTimer !== null) {
      clearTimeout(this.refreshTimer);
      this.refreshTimer = null;
    }
  }

  private closeWatches(): void {
    for (const source of this.sources) {
      source.close();
    }
    this.sources = [];
  }
}
