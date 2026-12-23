import { signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { of, throwError } from 'rxjs';
import { ApiService, Comment, Lease, Task, Taskrun } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceQuery, ResourceStore } from '../../core/informer/resource-store';
import { TaskDetail } from './task-detail';

function task(id: string, patch: Partial<Task> = {}): Task {
  return { type: 'task', plan: 'root', id, version: 1, title: `Title ${id}`, createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', spec: '', ...patch } as Task;
}

describe('TaskDetail', () => {
  let fixture: ComponentFixture<TaskDetail>;
  let detail: TaskDetail;
  let tasks: ReturnType<typeof signal<Task[]>>;
  let leases: ReturnType<typeof signal<Lease[]>>;
  let comments: ReturnType<typeof signal<Comment[]>>;
  let runs: ReturnType<typeof signal<Taskrun[]>>;
  let api: Record<string, ReturnType<typeof vi.fn>>;
  const subscribed: ResourceQuery[] = [];

  function setup(current: Task, extra: Partial<Task>[] = [], getTaskFails = false): void {
    tasks = signal<Task[]>([current, ...extra.map((patch) => task(String(patch.id)))]);
    leases = signal<Lease[]>([]);
    comments = signal<Comment[]>([]);
    runs = signal<Taskrun[]>([]);
    api = {
      getTask: vi.fn(() => (getTaskFails ? throwError(() => new Error('404')) : of(current))),
      listAudit: vi.fn(() =>
        of({
          items: [{ revision: 7, time: '2026-12-22T10:00:00Z', actor: 'arnaud', verb: 'patch', type: 'task', plan: 'root', id: current.id, patch: { status: 'started' } }],
          continue: null,
        }),
      ),
      whoami: vi.fn(() => of({ principal: 'arnaud' })),
      patchTask: vi.fn(() => of({})),
      createComment: vi.fn(() => of({})),
      patchComment: vi.fn(() => of({})),
    };
    const registry = {
      subscribe: (query: ResourceQuery) => {
        subscribed.push(query);
        const items = query.type === 'task' ? tasks : query.type === 'lease' ? leases : query.type === 'taskrun' ? runs : comments;
        const store = { items, status: signal('live') } as unknown as ResourceStore<never>;
        return { store, release: () => undefined };
      },
    };
    TestBed.configureTestingModule({
      imports: [TaskDetail],
      providers: [
        provideRouter([]),
        { provide: InformerRegistry, useValue: registry },
        { provide: ApiService, useValue: api },
      ],
    });
    fixture = TestBed.createComponent(TaskDetail);
    fixture.componentRef.setInput('plan', 'root');
    fixture.componentRef.setInput('id', current.id);
    detail = fixture.componentInstance;
    fixture.detectChanges();
  }

  afterEach(() => {
    subscribed.length = 0;
  });

  it('follows the task, its leases, taskruns and comments of the plan', () => {
    setup(task('t1'));
    expect(subscribed).toEqual([
      { plan: 'root', type: 'task' },
      { plan: 'root', type: 'lease' },
      { plan: 'root', type: 'taskrun' },
      { plan: 'root', type: 'comment', labelSelector: 'task=t1' },
    ]);
  });

  it('renders the spec as Markdown and shows the status', () => {
    setup(task('t1', { spec: '# Goal\n\nsee **this**' }));
    const element: HTMLElement = fixture.nativeElement;
    expect(element.querySelector('h1')?.textContent).toContain('Title t1');
    expect(element.querySelector('.panel .markdown strong')?.textContent).toBe('this');
    expect(element.querySelector('select[name="status"]')).not.toBeNull();
  });

  it('shows the holder and the remaining time of a live claim', () => {
    setup(task('t1'));
    leases.set([
      { type: 'lease', plan: 'root', id: 't1', version: 1, resourceType: 'task', holder: 'agent-1', expireTime: new Date(Date.now() + 125_000).toISOString() } as Lease,
    ]);
    fixture.detectChanges();
    const text = (fixture.nativeElement as HTMLElement).querySelector('#claim-title')?.parentElement?.textContent ?? '';
    expect(text).toContain('agent-1');
    expect(text).toMatch(/expires in 2m \d\ds/);
  });

  it('shows the activity log of the task', () => {
    setup(task('t1'));
    expect(api['listAudit']).toHaveBeenCalledWith({ type: 'task', plan: 'root', id: 't1' });
    expect((fixture.nativeElement as HTMLElement).querySelector('[data-revision="7"]')?.textContent).toContain('arnaud');
  });

  it('patches the status when it is changed to an open status', () => {
    setup(task('t1'));
    detail.setStatus(detail.task()!, 'started');
    expect(api['patchTask']).toHaveBeenCalledWith('root', 't1', { status: 'started' });
  });

  it('sends closing statuses to the board instead of patching them', () => {
    setup(task('t1'));
    detail.setStatus(detail.task()!, 'completed');
    expect(api['patchTask']).not.toHaveBeenCalled();
    expect(detail.actionError()).toMatch(/board/);
  });

  it('creates a comment on the task, and a context entry as kind context', () => {
    setup(task('t1'));
    detail.noteDraft.set('  hello ');
    detail.addNote(detail.task()!, 'comment');
    expect(api['createComment']).toHaveBeenCalledWith('root', { task: 't1', kind: 'comment', body: 'hello' });
    detail.contextDraft.set('ctx');
    detail.addNote(detail.task()!, 'context');
    expect(api['createComment']).toHaveBeenLastCalledWith('root', { task: 't1', kind: 'context', body: 'ctx' });
  });

  it('shows comments live from the store and offers edit only to the author', () => {
    setup(task('t1'));
    comments.set([
      { type: 'comment', plan: 'root', id: 'c1', version: 1, createdTime: '2026-12-22T10:00:00Z', updatedTime: '2026-12-22T10:00:00Z', createdBy: 'arnaud', updatedBy: 'arnaud', task: 't1', body: 'first note', kind: 'comment' } as Comment,
      { type: 'comment', plan: 'root', id: 'c2', version: 1, createdTime: '2026-12-22T10:01:00Z', updatedTime: '2026-12-22T10:01:00Z', createdBy: 'someone', updatedBy: 'someone', task: 't1', body: 'other', kind: 'comment' } as Comment,
    ]);
    fixture.detectChanges();
    const element = fixture.nativeElement as HTMLElement;
    expect(element.querySelector('[data-comment="c1"]')?.textContent).toContain('first note');
    expect(element.querySelector('[data-comment="c1"] button')?.textContent).toContain('edit');
    expect(element.querySelector('[data-comment="c2"] button')).toBeNull();
  });

  it('adds a blocker that exists, and refuses an unknown one without patching', () => {
    setup(task('t1'), [{ id: 't2' }]);
    detail.blockerDraft.set('nope');
    detail.addBlocker(detail.task()!);
    expect(api['patchTask']).not.toHaveBeenCalled();
    expect(detail.blockerError()).toMatch(/No task nope/);

    detail.blockerDraft.set('t2');
    detail.addBlocker(detail.task()!);
    expect(api['patchTask']).toHaveBeenCalledWith('root', 't1', { blockedBy: ['t2'] });
  });

  it('removes a blocker with the full remaining list', () => {
    setup(task('t1', { blockedBy: ['t2', 't3'] }), [{ id: 't2' }, { id: 't3' }]);
    detail.removeBlocker(detail.task()!, 't2');
    expect(api['patchTask']).toHaveBeenCalledWith('root', 't1', { blockedBy: ['t3'] });
  });

  it('says so when the task cannot be read', () => {
    setup(task('t1'), [], true);
    tasks.set([]);
    fixture.detectChanges();
    expect(detail.loadFailed()).toBe(true);
    expect((fixture.nativeElement as HTMLElement).textContent).toContain('was not found in plan root');
  });
});
