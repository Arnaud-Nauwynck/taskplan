import { signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { of } from 'rxjs';
import { ApiService, Lease, Task, View, ViewCreate } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceQuery, ResourceStore } from '../../core/informer/resource-store';
import { Board } from './board';

function task(id: string, patch: Partial<Task> = {}): Task {
  return { type: 'task', plan: 'root', id, version: 1, title: `Title ${id}`, createdTime: '', updatedTime: '', createdBy: '', updatedBy: '', spec: '', ...patch } as Task;
}

describe('Board', () => {
  let fixture: ComponentFixture<Board>;
  let board: Board;
  let tasks: ReturnType<typeof signal<Task[]>>;
  let leases: ReturnType<typeof signal<Lease[]>>;
  let patchTask: ReturnType<typeof vi.fn>;
  let listViews: ReturnType<typeof vi.fn>;
  let createView: ReturnType<typeof vi.fn>;
  const subscribed: ResourceQuery[] = [];

  beforeEach(() => {
    tasks = signal<Task[]>([
      task('t-backlog', { status: 'backlog' }),
      task('t-open', { labels: { ready: 'true' } }),
      task('t-started', { status: 'started' }),
    ]);
    leases = signal<Lease[]>([
      { type: 'lease', plan: 'root', id: 't-started', version: 1, resourceType: 'task' } as Lease,
    ]);
    patchTask = vi.fn(() => of({}));
    listViews = vi.fn(() =>
      of({
        items: [
          { type: 'view', plan: 'root', id: 'ready-work', version: 1, targetType: 'task', labelSelector: 'ready=true', q: 'open' } as View,
          { type: 'view', plan: 'root', id: 'other-type', version: 1, targetType: 'taskrun' } as View,
        ],
        version: 1,
        continue: null,
      }),
    );
    createView = vi.fn((_plan: string, body: ViewCreate) => of({ type: 'view', plan: 'root', version: 1, ...body } as View));
    const registry = {
      subscribe: (query: ResourceQuery) => {
        subscribed.push(query);
        const items = query.type === 'task' ? tasks : leases;
        const store = { items, status: signal('live') } as unknown as ResourceStore<Task & Lease>;
        return { store, release: () => undefined };
      },
    };
    TestBed.configureTestingModule({
      imports: [Board],
      providers: [
        { provide: InformerRegistry, useValue: registry },
        { provide: ApiService, useValue: { patchTask, listViews, createView } },
      ],
    });
    fixture = TestBed.createComponent(Board);
    fixture.componentRef.setInput('plan', 'root');
    board = fixture.componentInstance;
    fixture.detectChanges();
  });

  function dropOn(column: Parameters<Board['onDrop']>[1], dragged: Task) {
    board.onDragStart(dragged);
    board.onDrop({ preventDefault: () => undefined } as DragEvent, column);
  }

  it('follows the plan with a task and a lease store', () => {
    expect(subscribed).toEqual([
      { plan: 'root', type: 'task' },
      { plan: 'root', type: 'lease' },
    ]);
  });

  it('shows a card per task in its column with ready and claimed badges', () => {
    const element: HTMLElement = fixture.nativeElement;
    const column = (name: string) => element.querySelector(`[data-column="${name}"]`) as HTMLElement;
    expect(column('backlog').querySelector('[data-task="t-backlog"]')).not.toBeNull();
    expect(column('unstarted').querySelector('[data-task="t-open"] .badge.ready')).not.toBeNull();
    expect(column('started').querySelector('[data-task="t-started"] .badge.claimed')).not.toBeNull();
  });

  it('patches only the status when a card moves to an open column', () => {
    dropOn('started', tasks()[0]);
    expect(patchTask).toHaveBeenCalledWith('root', 't-backlog', { status: 'started' });
    expect(board.pendingClose()).toBeNull();
  });

  it('patches an inherited task through the plan that owns it', () => {
    dropOn('started', task('t-inherited', { plan: 'parent', status: 'unstarted' }));
    expect(patchTask).toHaveBeenCalledWith('parent', 't-inherited', { status: 'started' });
  });

  it('does nothing when a card is dropped on its own column', () => {
    dropOn('backlog', tasks()[0]);
    expect(patchTask).not.toHaveBeenCalled();
  });

  it('asks for the close fields before moving a card to completed', () => {
    dropOn('completed', tasks()[2]);
    expect(patchTask).not.toHaveBeenCalled();
    expect(board.pendingClose()?.task.id).toBe('t-started');
    expect(board.closeProblems()).toEqual(['closeReason', 'outputSummary', 'outputFiles']);

    board.confirmClose();
    expect(patchTask).not.toHaveBeenCalled();
  });

  it('sends the close fields in the merge-patch once the dialog is complete', () => {
    dropOn('canceled', tasks()[1]);
    board.closeForm = { closeReason: 'done', duplicateOf: '', outputSummary: 'Shipped', outputFiles: 'board.ts' };
    expect(board.closeProblems()).toEqual([]);

    board.confirmClose();
    expect(patchTask).toHaveBeenCalledWith('root', 't-open', {
      status: 'canceled',
      closeReason: 'done',
      outputSummary: 'Shipped',
      outputFiles: ['board.ts'],
    });
    expect(board.pendingClose()).toBeNull();
  });

  it('keeps the dialog open when the move fails', () => {
    patchTask.mockReturnValueOnce({ subscribe: (observer: { error: (e: unknown) => void }) => observer.error(new Error('422')) });
    dropOn('completed', tasks()[0]);
    board.closeForm = { closeReason: 'done', duplicateOf: '', outputSummary: 'x', outputFiles: 'y' };
    board.confirmClose();
    expect(board.pendingClose()?.task.id).toBe('t-backlog');
    expect(board.moveError()).toContain('t-backlog');
  });

  it('filters the cards by text', () => {
    board.setFilter('open');
    fixture.detectChanges();
    const element: HTMLElement = fixture.nativeElement;
    expect(element.querySelectorAll('.card').length).toBe(1);
    expect(element.querySelector('[data-task="t-open"]')).not.toBeNull();
  });

  it('lists only the views that target tasks', () => {
    expect(listViews).toHaveBeenCalledWith('root', { inherit: true });
    expect(board.views().map((view) => view.id)).toEqual(['ready-work']);
  });

  it('applies a view: its search text and label selector follow the view', () => {
    board.applyView('ready-work');
    fixture.detectChanges();
    expect(board.activeView()).toBe('ready-work');
    expect(board.filterText()).toBe('open');
    expect(board.labelSelector()).toBe('ready=true');
    expect(subscribed).toContainEqual({ plan: 'root', type: 'task', labelSelector: 'ready=true' });
  });

  it('leaves the view when the search text is edited', () => {
    board.applyView('ready-work');
    board.setFilter('other');
    expect(board.activeView()).toBeNull();
  });

  it('saves the current search as a board view of tasks', () => {
    board.setFilter('open');
    board.saveView('  mine  ', true);
    expect(createView).toHaveBeenCalledWith('root', {
      id: 'mine',
      targetType: 'task',
      labelSelector: undefined,
      q: 'open',
      display: 'board',
      shared: true,
    });
    expect(board.activeView()).toBe('mine');
  });
});
