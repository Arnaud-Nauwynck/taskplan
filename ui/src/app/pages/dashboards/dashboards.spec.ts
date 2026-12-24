import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting, TestRequest } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { NGX_ECHARTS_CONFIG } from 'ngx-echarts';
import { API_BASE } from '../../api';
import { EVENT_SOURCE_FACTORY, WatchSource } from '../../core/informer/event-source';
import { REFRESH_DEBOUNCE_MS, Dashboards } from './dashboards';

interface FakeSource {
  url: string;
  listeners: Map<string, () => void>;
  close: ReturnType<typeof vi.fn>;
  addEventListener(name: string, listener: () => void): void;
}

interface FakeChart {
  setOption: ReturnType<typeof vi.fn>;
  resize: ReturnType<typeof vi.fn>;
  dispose: ReturnType<typeof vi.fn>;
  isDisposed: () => boolean;
}

describe('Dashboards', () => {
  let fixture: ComponentFixture<Dashboards>;
  let httpMock: HttpTestingController;
  let sources: FakeSource[];
  let charts: FakeChart[];

  beforeEach(() => {
    vi.useFakeTimers();
    sources = [];
    charts = [];
    TestBed.configureTestingModule({
      imports: [Dashboards],
      providers: [
        provideHttpClient(),
        provideHttpClientTesting(),
        { provide: API_BASE, useValue: '/api/v1' },
        {
          provide: EVENT_SOURCE_FACTORY,
          useValue: (url: string) => {
            const source: FakeSource = {
              url,
              listeners: new Map(),
              close: vi.fn(),
              addEventListener(name, listener) {
                this.listeners.set(name, listener);
              },
            };
            sources.push(source);
            return source as unknown as WatchSource;
          },
        },
      ],
    });
    // jsdom has neither canvas nor ResizeObserver: ngx-echarts gets a fake of each.
    vi.stubGlobal(
      'ResizeObserver',
      class {
        observe(): void {
          // nothing to observe in jsdom
        }
        unobserve(): void {
          // nothing was observed
        }
      },
    );
    const init = () => {
      const chart: FakeChart = { setOption: vi.fn(), resize: vi.fn(), dispose: vi.fn(), isDisposed: () => false };
      charts.push(chart);
      return chart;
    };
    TestBed.overrideProvider(NGX_ECHARTS_CONFIG, { useValue: { echarts: { init } } });
    httpMock = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(Dashboards);
    fixture.detectChanges();
  });

  afterEach(() => {
    httpMock.verify();
    fixture.destroy();
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  /** The five aggregation requests of one load, answered with the given numbers. */
  function answerLoad(task: number): void {
    const requests = httpMock.match((request) => request.url.includes('/plans/root/'));
    expect(requests).toHaveLength(5);
    for (const request of requests) {
      answer(request, task);
    }
  }

  function answer(request: TestRequest, task: number): void {
    const type = request.request.url.split('/').pop();
    const aggregate = request.request.params.get('aggregate');
    expect(aggregate).toBe('count');
    if (type === 'task' && request.request.params.has('bucket')) {
      request.flush({ buckets: [{ groupBy: {}, time: '2026-12-22', count: task }], version: 7 });
    } else if (type === 'task') {
      request.flush({ groups: [{ key: {}, count: 3 }], version: 7 });
    } else if (type === 'lease') {
      request.flush({ groups: [{ key: { holder: 'agent-a' }, count: 2 }], version: 9 });
    } else {
      request.flush({ buckets: [{ groupBy: { phase: 'succeeded' }, time: '2026-12-22', count: 4 }], version: 11 });
    }
  }

  it('loads every number from aggregation requests only, never a list of items', async () => {
    answerLoad(5);
    fixture.detectChanges();

    const snapshot = fixture.componentInstance.snapshot();
    expect(snapshot).not.toBeNull();
    expect(fixture.componentInstance.completedTotal()).toBe(5);
    expect(fixture.componentInstance.readyTotal()).toBe(3);
    expect(fixture.componentInstance.claimsTotal()).toBe(2);
    expect(fixture.componentInstance.runsTotal()).toBe(4);
    expect(fixture.componentInstance.hasClaims()).toBe(true);
    // ngx-echarts creates each chart in a timeout after the view is rendered.
    await vi.advanceTimersByTimeAsync(0);
    expect(charts).toHaveLength(4);
    for (const chart of charts) {
      expect(chart.setOption).toHaveBeenCalled();
    }
  });

  it('watches the three types from the load revisions', () => {
    answerLoad(1);

    expect(sources.map((source) => source.url)).toEqual([
      '/api/v1/plans/root/task?watch=true&sinceVersion=7',
      '/api/v1/plans/root/lease?watch=true&sinceVersion=9',
      '/api/v1/plans/root/taskrun?watch=true&sinceVersion=11',
    ]);
  });

  it('refetches once, debounced, after a burst of watch events', () => {
    answerLoad(1);
    const taskWatch = sources[0];
    const leaseWatch = sources[1];

    taskWatch.listeners.get('MODIFIED')?.();
    taskWatch.listeners.get('ADDED')?.();
    leaseWatch.listeners.get('DELETED')?.();
    expect(httpMock.match(() => true)).toHaveLength(0);

    vi.advanceTimersByTime(REFRESH_DEBOUNCE_MS);
    answerLoad(2);

    expect(fixture.componentInstance.completedTotal()).toBe(2);
    expect(taskWatch.close).toHaveBeenCalled();
  });

  it('closes the watches when the page goes away', () => {
    answerLoad(1);
    fixture.destroy();
    expect(sources.every((source) => source.close.mock.calls.length > 0)).toBe(true);
  });
});
