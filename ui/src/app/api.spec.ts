import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { ApiService, Task } from './api';

describe('the generated API client', () => {
  let api: ApiService;
  let http: HttpTestingController;

  beforeEach(() => {
    TestBed.configureTestingModule({
      providers: [provideHttpClient(), provideHttpClientTesting()],
    });
    api = TestBed.inject(ApiService);
    http = TestBed.inject(HttpTestingController);
  });

  afterEach(() => http.verify());

  it('lists with only the options that are set', () => {
    let titles: unknown[] = [];
    api
      .listTasks('a.b', { inherit: false, limit: 5 })
      .subscribe((page) => (titles = page.items.map((task: Task) => task['title'])));

    const request = http.expectOne((r) => r.url === '/api/v1/plans/a.b/task');
    expect(request.request.method).toBe('GET');
    expect(request.request.params.keys()).toEqual(['inherit', 'limit']);
    expect(request.request.params.get('inherit')).toBe('false');
    request.flush({ items: [{ title: 'first' }], version: 1, continue: null });
    expect(titles).toEqual(['first']);
  });

  it('sends a merge-patch with its precondition', () => {
    api.patchTask('a', '2026-12-22:1', { title: 'new' }, { ifMatch: '"7"' }).subscribe();

    const request = http.expectOne('/api/v1/plans/a/task/2026-12-22%3A1');
    expect(request.request.method).toBe('PATCH');
    expect(request.request.body).toEqual({ title: 'new' });
    expect(request.request.headers.get('Content-Type')).toBe('application/merge-patch+json');
    expect(request.request.headers.get('If-Match')).toBe('"7"');
    request.flush({});
  });

  it('builds the URLs to watch', () => {
    expect(api.listTasksWatchUrl('a', { sinceVersion: 3 })).toBe(
      '/api/v1/plans/a/task?watch=true&sinceVersion=3',
    );
    expect(api.watchTypesUrl(['task', 'plan'])).toBe('/api/v1/watch?types=task%2Cplan');
  });
});
