import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { provideHttpClient } from '@angular/common/http';
import { TestBed } from '@angular/core/testing';
import { EVENT_SOURCE_FACTORY, WatchSource } from './event-source';
import { InformerRegistry } from './informer.registry';
import { StoredResource } from './resource-store';

interface Item extends StoredResource {
  title: string;
}

/** An EventSource double: the test fires the events and the connection changes. */
class FakeEventSource {
  static instances: FakeEventSource[] = [];

  readyState = 0; // CONNECTING
  onopen: (() => void) | null = null;
  onerror: (() => void) | null = null;
  closed = false;
  private readonly listeners = new Map<string, ((event: MessageEvent<string>) => void)[]>();

  constructor(readonly url: string) {
    FakeEventSource.instances.push(this);
  }

  addEventListener(type: string, listener: (event: MessageEvent<string>) => void): void {
    this.listeners.set(type, [...(this.listeners.get(type) ?? []), listener]);
  }

  close(): void {
    this.closed = true;
    this.readyState = 2; // CLOSED
  }

  open(): void {
    this.readyState = 1; // OPEN
    this.onopen?.();
  }

  emit(type: string, data: unknown): void {
    const event = { type, data: JSON.stringify(data) } as MessageEvent<string>;
    for (const listener of this.listeners.get(type) ?? []) {
      listener(event);
    }
  }
}

const LIST_URL = '/api/v1/plans/root/task';

function task(id: string, title: string, version: number): Item {
  return { id, title, version };
}

/** Lets the pending list promise settle. */
async function settle(): Promise<void> {
  await new Promise((resolve) => setTimeout(resolve, 0));
}

describe('InformerRegistry', () => {
  let http: HttpTestingController;
  let registry: InformerRegistry;

  beforeEach(() => {
    FakeEventSource.instances = [];
    TestBed.configureTestingModule({
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: EVENT_SOURCE_FACTORY, useValue: (url: string) => new FakeEventSource(url) as unknown as WatchSource },
      ],
    });
    http = TestBed.inject(HttpTestingController);
    registry = TestBed.inject(InformerRegistry);
  });

  afterEach(() => {
    http.verify();
    vi.useRealTimers();
  });

  /** Answers the initial list of the root task type with the given items and revision. */
  async function answerList(items: Item[], version: number, next: string | null = null): Promise<void> {
    const req = http.expectOne((r) => r.url === LIST_URL && r.params.get('continue') === null);
    req.flush({ items, version, continue: next });
    await settle();
  }

  it('lists, then watches from the list revision and applies ADDED, MODIFIED and DELETED', async () => {
    const sub = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    await answerList([task('a', 'first', 5)], 5);

    expect(FakeEventSource.instances).toHaveLength(1);
    const source = FakeEventSource.instances[0];
    expect(source.url).toBe(`${LIST_URL}?watch=true&sinceVersion=5`);
    source.open();
    expect(sub.store.status()).toBe('live');

    source.emit('ADDED', { event: 'ADDED', version: 6, object: task('b', 'second', 6) });
    expect(sub.store.items().map((item) => item.id)).toEqual(['a', 'b']);

    source.emit('MODIFIED', { event: 'MODIFIED', version: 7, object: task('a', 'first, edited', 7) });
    expect(sub.store.items().find((item) => item.id === 'a')?.title).toBe('first, edited');

    source.emit('DELETED', { event: 'DELETED', version: 8, object: task('b', 'second', 8) });
    expect(sub.store.items().map((item) => item.id)).toEqual(['a']);
    expect(sub.store.version()).toBe(8);

    source.emit('BOOKMARK', { event: 'BOOKMARK', version: 9 });
    expect(sub.store.version()).toBe(9);
    sub.release();
  });

  it('reads every list page with continue tokens', async () => {
    const sub = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    await answerList([task('a', 'a', 1)], 3, 'next-page');
    const second = http.expectOne((r) => r.url === LIST_URL && r.params.get('continue') === 'next-page');
    second.flush({ items: [task('b', 'b', 2)], version: 3, continue: null });
    await settle();

    expect(sub.store.items().map((item) => item.id)).toEqual(['a', 'b']);
    FakeEventSource.instances[0].open();
    expect(sub.store.status()).toBe('live');
    sub.release();
  });

  it('lets the browser resume a dropped stream without relisting', async () => {
    const sub = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    await answerList([], 0);
    const source = FakeEventSource.instances[0];
    source.open();

    source.readyState = 0; // the browser is retrying with Last-Event-ID
    source.onerror?.();
    expect(sub.store.status()).toBe('reconnecting');
    expect(source.closed).toBe(false);
    expect(FakeEventSource.instances).toHaveLength(1);

    source.open();
    expect(sub.store.status()).toBe('live');
    sub.release();
  });

  it('relists when the server reports 410 for the watch', async () => {
    const sub = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    await answerList([task('a', 'a', 5)], 5);
    const source = FakeEventSource.instances[0];
    source.open();

    source.emit('ERROR', { event: 'ERROR', error: { code: 'compacted', status: 410 } });
    expect(source.closed).toBe(true);

    await answerList([task('z', 'z', 40)], 40);
    expect(sub.store.items().map((item) => item.id)).toEqual(['z']);
    expect(FakeEventSource.instances).toHaveLength(2);
    expect(FakeEventSource.instances[1].url).toBe(`${LIST_URL}?watch=true&sinceVersion=40`);
    sub.release();
  });

  it('relists after a delay when the browser gives up on the stream', async () => {
    vi.useFakeTimers();
    const sub = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    await vi.advanceTimersByTimeAsync(0);
    http.expectOne((r) => r.url === LIST_URL).flush({ items: [], version: 1, continue: null });
    await vi.advanceTimersByTimeAsync(0);

    const source = FakeEventSource.instances[0];
    source.readyState = 2;
    source.onerror?.();
    expect(sub.store.status()).toBe('error');

    await vi.advanceTimersByTimeAsync(1000);
    http.expectOne((r) => r.url === LIST_URL).flush({ items: [task('c', 'c', 2)], version: 2, continue: null });
    await vi.advanceTimersByTimeAsync(0);

    expect(sub.store.items().map((item) => item.id)).toEqual(['c']);
    FakeEventSource.instances[1].open();
    expect(sub.store.status()).toBe('live');
    sub.release();
  });

  it('shares one list and one stream between views, and stops them with the last one', async () => {
    const first = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    const second = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    expect(first.store).toBe(second.store);
    await answerList([], 1);
    expect(FakeEventSource.instances).toHaveLength(1);

    first.release();
    first.release(); // a second release of the same hold changes nothing
    expect(FakeEventSource.instances[0].closed).toBe(false);
    expect(registry.size).toBe(1);

    second.release();
    expect(FakeEventSource.instances[0].closed).toBe(true);
    expect(registry.size).toBe(0);
    expect(first.store.status()).toBe('closed');
  });

  it('keeps separate stores for different label selectors', async () => {
    const all = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    const filtered = registry.subscribe<Item>({ plan: 'root', type: 'task', labelSelector: 'team=ui' });
    expect(all.store).not.toBe(filtered.store);
    http.expectOne((r) => r.url === LIST_URL && r.params.get('labelSelector') === null).flush({ items: [], version: 0, continue: null });
    http.expectOne((r) => r.url === LIST_URL && r.params.get('labelSelector') === 'team=ui').flush({ items: [], version: 0, continue: null });
    await settle();
    expect(registry.size).toBe(2);
    all.release();
    filtered.release();
  });

  it('marks a list longer than the cap as paged and opens no watch', async () => {
    const sub = registry.subscribe<Item>({ plan: 'root', type: 'task' });
    const items = Array.from({ length: 2001 }, (_, index) => task(`t${index}`, 'x', index + 1)); // above the 2000 cap
    http.expectOne((r) => r.url === LIST_URL).flush({ items, version: 2001, continue: null });
    await settle();

    expect(sub.store.status()).toBe('paged');
    expect(FakeEventSource.instances).toHaveLength(0);
    sub.release();
  });
});
