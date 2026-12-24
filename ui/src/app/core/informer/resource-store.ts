import { HttpClient, HttpParams } from '@angular/common/http';
import { computed, signal } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { WatchSource } from './fetch-event-source';

/** A resource as the store keeps it: identified by its id, revised by its version. */
export interface StoredResource {
  id: string;
  version: number;
}

/** One page of a list, as GET /plans/{plan}/{type} answers it. */
interface ListPage<T> {
  items: T[];
  version: number;
  continue: string | null;
}

/** What a store follows: the resources of one type in one plan, optionally filtered by label. */
export interface ResourceQuery {
  plan: string;
  type: string;
  labelSelector?: string;
}

/**
 * Where the store is in its life cycle.
 * - idle: not started; loading: listing; live: watching; reconnecting: the watch broke and is being resumed or relisted.
 * - paged: the list was cut at the cap, so no watch is opened and views should page on the server.
 * - error: the last list or watch failed; a retry is scheduled.
 * - closed: stopped by its last subscriber.
 */
export type ConnectionStatus = 'idle' | 'loading' | 'live' | 'reconnecting' | 'paged' | 'error' | 'closed';

export interface ResourceStoreOptions {
  /** Most items kept from the initial list; a longer list is marked paged. */
  maxItems: number;
  /** Items asked per list page. */
  pageSize: number;
  /** First retry delay in milliseconds; doubles on each failure up to maxRetryDelay. */
  retryDelay: number;
  maxRetryDelay: number;
}

export const DEFAULT_STORE_OPTIONS: ResourceStoreOptions = {
  maxItems: 2000,
  pageSize: 500,
  retryDelay: 1000,
  maxRetryDelay: 30000,
};

/** The collaborators a store needs; supplied by the registry, replaced by fakes in tests. */
export interface ResourceStoreDeps {
  http: HttpClient;
  apiBase: string;
  openEventSource: (url: string) => WatchSource;
}

const EVENT_CLOSED = 2; // EventSource.CLOSED, spelled out so that fakes need not carry the constant
const WATCH_EVENTS = ['ADDED', 'MODIFIED', 'DELETED'] as const;
const GONE = 410;

/**
 * Client-side informer for one (plan, type, labelSelector): an initial list followed by an SSE watch, kept in
 * signals so that views derive from {@link items}.
 *
 * - The list reads every page up to {@link ResourceStoreOptions.maxItems}; a longer list marks the store paged.
 * - The watch starts after the list's revision. The source resumes it with Last-Event-ID when the stream drops;
 *   when the server cannot resume (410, or the stream is refused) the store relists and watches again, with backoff.
 */
export class ResourceStore<T extends StoredResource> {
  private readonly entries = signal<ReadonlyMap<string, T>>(new Map());

  /** The resources, in no particular order; views sort them. */
  readonly items = computed(() => [...this.entries().values()]);
  readonly status = signal<ConnectionStatus>('idle');
  /** Revision the store is at: the last change or bookmark seen, or the list's revision. */
  readonly version = signal<number | null>(null);

  private source: WatchSource | null = null;
  private retryTimer: ReturnType<typeof setTimeout> | null = null;
  private generation = 0;
  private failures = 0;
  private revision: number | null = null;

  constructor(
    readonly query: ResourceQuery,
    private readonly deps: ResourceStoreDeps,
    private readonly options: ResourceStoreOptions = DEFAULT_STORE_OPTIONS,
  ) {}

  /** Lists, then watches. Called once by the registry when the first subscriber arrives. */
  start(): void {
    void this.load();
  }

  /** Closes the watch and drops pending results and retries. */
  stop(): void {
    this.generation++;
    this.closeSource();
    this.clearRetry();
    this.status.set('closed');
  }

  private async load(): Promise<void> {
    const generation = ++this.generation;
    this.closeSource();
    this.clearRetry();
    this.status.set('loading');
    let page: { items: T[]; version: number; truncated: boolean };
    try {
      page = await this.listAll();
    } catch {
      if (generation === this.generation) {
        this.fail(true);
      }
      return;
    }
    if (generation !== this.generation) {
      return;
    }
    const next = new Map<string, T>();
    for (const item of page.items) {
      next.set(item.id, item);
    }
    this.entries.set(next);
    this.revision = page.version;
    this.version.set(page.version);
    if (page.truncated) {
      this.status.set('paged');
      return;
    }
    this.watch();
  }

  /** Reads every page, stopping at the cap. */
  private async listAll(): Promise<{ items: T[]; version: number; truncated: boolean }> {
    const items: T[] = [];
    let token: string | null = null;
    let version: number;
    do {
      let params = new HttpParams().set('limit', String(this.options.pageSize));
      if (this.query.labelSelector) {
        params = params.set('labelSelector', this.query.labelSelector);
      }
      if (token !== null) {
        params = params.set('continue', token);
      }
      const page: ListPage<T> = await firstValueFrom(
        this.deps.http.get<ListPage<T>>(this.listUrl(), { params }),
      );
      version = page.version;
      items.push(...page.items);
      token = page.continue;
      if (items.length > this.options.maxItems) {
        return { items: items.slice(0, this.options.maxItems), version, truncated: true };
      }
    } while (token !== null);
    return { items, version, truncated: false };
  }

  private watch(): void {
    const source = this.deps.openEventSource(this.watchUrl());
    this.source = source;
    source.onopen = () => {
      if (this.source !== source) {
        return;
      }
      this.failures = 0;
      this.status.set('live');
    };
    for (const name of WATCH_EVENTS) {
      source.addEventListener(name, (event) => {
        if (this.source === source) {
          this.applyChange(event as MessageEvent<string>);
        }
      });
    }
    source.addEventListener('BOOKMARK', (event) => {
      if (this.source === source) {
        this.advance(parseJson<{ version: number }>((event as MessageEvent<string>).data).version);
      }
    });
    source.addEventListener('ERROR', (event) => {
      if (this.source !== source) {
        return;
      }
      const status = parseJson<{ error?: { status?: number } }>((event as MessageEvent<string>).data).error?.status;
      this.closeSource();
      if (status === GONE) {
        // The revision is no longer retained: list again at once.
        void this.load();
      } else {
        this.fail(true);
      }
    });
    source.onerror = () => {
      if (this.source !== source) {
        return;
      }
      if (source.readyState === EVENT_CLOSED) {
        // The source gave up (the watch was refused): relist after a delay.
        this.closeSource();
        this.fail(true);
      } else {
        // The source is resuming the stream itself, with Last-Event-ID.
        this.status.set('reconnecting');
      }
    };
  }

  private applyChange(event: MessageEvent<string>): void {
    const change = parseJson<{ version: number; object: T }>(event.data);
    if (change.object) {
      const object = change.object;
      this.entries.update((current) => {
        const next = new Map(current);
        if (event.type === 'DELETED') {
          next.delete(object.id);
        } else {
          next.set(object.id, object);
        }
        return next;
      });
    }
    this.advance(change.version);
  }

  private advance(version: number): void {
    if (this.revision === null || version > this.revision) {
      this.revision = version;
      this.version.set(version);
    }
  }

  /** Schedules a retry with backoff; the retry relists, which is always safe. */
  private fail(retry: boolean): void {
    this.failures++;
    if (!retry) {
      return;
    }
    this.status.set('error');
    const delay = Math.min(this.options.maxRetryDelay, this.options.retryDelay * 2 ** (this.failures - 1));
    const generation = this.generation;
    this.clearRetry();
    this.retryTimer = setTimeout(() => {
      this.retryTimer = null;
      if (generation === this.generation) {
        void this.load();
      }
    }, delay);
  }

  private closeSource(): void {
    this.source?.close();
    this.source = null;
  }

  private clearRetry(): void {
    if (this.retryTimer !== null) {
      clearTimeout(this.retryTimer);
      this.retryTimer = null;
    }
  }

  private listUrl(): string {
    return `${this.deps.apiBase}/plans/${encodeURIComponent(this.query.plan)}/${encodeURIComponent(this.query.type)}`;
  }

  private watchUrl(): string {
    const params = new URLSearchParams({ watch: 'true' });
    if (this.query.labelSelector) {
      params.set('labelSelector', this.query.labelSelector);
    }
    if (this.revision !== null) {
      params.set('sinceVersion', String(this.revision));
    }
    return `${this.listUrl()}?${params.toString()}`;
  }
}

function parseJson<T>(data: string): T {
  return JSON.parse(data) as T;
}
