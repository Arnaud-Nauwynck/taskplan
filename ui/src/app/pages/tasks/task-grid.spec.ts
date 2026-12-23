import { HttpErrorResponse } from '@angular/common/http';
import { signal } from '@angular/core';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { CellEditRequestEvent } from 'ag-grid-community';
import { Subject, of, throwError } from 'rxjs';
import { ApiService, Lease, Task } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceQuery, ResourceStore } from '../../core/informer/resource-store';
import { TaskGrid } from './task-grid';
import { TaskRow } from './task-grid.model';

function task(id: string, patch: Partial<Task> = {}): Task {
  return { type: 'task', plan: 'root', id, version: 1, title: `Title ${id}`, createdTime: '2026-12-19T10:00:00Z', updatedTime: '2026-12-19T11:00:00Z', createdBy: '', updatedBy: '', spec: '', ...patch } as Task;
}

function editEvent(row: TaskRow, field: string, newValue: unknown): CellEditRequestEvent<TaskRow> {
  return { data: row, colDef: { field }, newValue, oldValue: undefined, source: 'edit' } as unknown as CellEditRequestEvent<TaskRow>;
}

describe('TaskGrid', () => {
  let fixture: ComponentFixture<TaskGrid>;
  let grid: TaskGrid;
  let tasks: ReturnType<typeof signal<Task[]>>;
  let leases: ReturnType<typeof signal<Lease[]>>;
  let patchTask: ReturnType<typeof vi.fn>;
  let patchResult: Subject<unknown>;
  const subscribed: ResourceQuery[] = [];

  beforeEach(() => {
    tasks = signal<Task[]>([
      task('t-backlog', { status: 'backlog', priority: 2 }),
      task('t-ready', { labels: { ready: 'true', area: 'ui' }, priority: 1 }),
      task('t-started', { status: 'started' }),
    ]);
    leases = signal<Lease[]>([{ type: 'lease', plan: 'root', id: 't-started', version: 1, resourceType: 'task', holder: 'agent-a' } as Lease]);
    patchResult = new Subject<unknown>();
    patchTask = vi.fn(() => patchResult);
    const registry = {
      subscribe: (query: ResourceQuery) => {
        subscribed.push(query);
        const items = query.type === 'task' ? tasks : leases;
        const store = { items, status: signal('live') } as unknown as ResourceStore<Task & Lease>;
        return { store, release: () => undefined };
      },
    };
    TestBed.configureTestingModule({
      imports: [TaskGrid],
      providers: [
        { provide: InformerRegistry, useValue: registry },
        { provide: ApiService, useValue: { patchTask } },
      ],
    });
    fixture = TestBed.createComponent(TaskGrid);
    fixture.componentRef.setInput('plan', 'root');
    grid = fixture.componentInstance;
    fixture.detectChanges();
  });

  afterEach(() => {
    fixture.destroy();
  });

  function rowOf(id: string): TaskRow {
    const row = grid.rows().find((candidate) => candidate.id === id);
    if (row === undefined) {
      throw new Error(`no row ${id}`);
    }
    return row;
  }

  it('follows the plan with a task and a lease store', () => {
    expect(subscribed).toEqual([
      { plan: 'root', type: 'task' },
      { plan: 'root', type: 'lease' },
    ]);
  });

  it('builds a row per task with its holder and ready flag', () => {
    expect(grid.rows().map((row) => row.id).sort()).toEqual(['t-backlog', 't-ready', 't-started']);
    expect(rowOf('t-started').holder).toBe('agent-a');
    expect(rowOf('t-ready').ready).toBe(true);
  });

  it('follows the task store: a change shows in the rows', () => {
    tasks.set([task('t-new', { status: 'unstarted' })]);
    fixture.detectChanges();
    expect(grid.rows().map((row) => row.id)).toEqual(['t-new']);
  });

  it('sends an inline status change as a merge-patch of that task', () => {
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'status', 'started'));
    expect(patchTask).toHaveBeenCalledWith('root', 't-backlog', { status: 'started' });
    expect(grid.editError()).toBeNull();
  });

  it('sends an inline priority change, clearing it with null', () => {
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'priority', 4));
    grid.onCellEditRequest(editEvent(rowOf('t-ready'), 'priority', null));
    expect(patchTask).toHaveBeenNthCalledWith(1, 'root', 't-backlog', { priority: 4 });
    expect(patchTask).toHaveBeenNthCalledWith(2, 'root', 't-ready', { priority: null });
  });

  it('sends labels as a merge-patch that keeps the ready label', () => {
    grid.onCellEditRequest(editEvent(rowOf('t-ready'), 'labels', 'area=api'));
    expect(patchTask).toHaveBeenCalledWith('root', 't-ready', { labels: { area: 'api' } });
  });

  it('does not call the API for an edit that changes nothing or is not allowed', () => {
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'status', 'backlog'));
    expect(patchTask).not.toHaveBeenCalled();
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'priority', -3));
    expect(patchTask).not.toHaveBeenCalled();
    expect(grid.editError()).toContain('Priority must be a whole number');
  });

  it('shows the reason the server gives for a refused edit', () => {
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'status', 'completed'));
    patchResult.error(
      new HttpErrorResponse({
        status: 422,
        error: { title: 'Admission denied', detail: 'closeReason is required when a task is completed' },
      }),
    );
    expect(grid.editError()).toBe('t-backlog: closeReason is required when a task is completed');
  });

  it('falls back to a generic message when the server gives no reason', () => {
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'status', 'started'));
    patchResult.error(new HttpErrorResponse({ status: 500 }));
    expect(grid.editError()).toBe('t-backlog: could not change status');
  });

  it('clears the error when the next edit is accepted', () => {
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'priority', 1.5));
    expect(grid.editError()).not.toBeNull();
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'status', 'started'));
    expect(grid.editError()).toBeNull();
  });

  it('renders the grid host', () => {
    const element: HTMLElement = fixture.nativeElement;
    expect(element.querySelector('[data-testid="task-grid"]')).not.toBeNull();
  });

  it('shows a generic message when the request fails without an HTTP reason', () => {
    patchTask.mockReturnValueOnce(of({}));
    grid.onCellEditRequest(editEvent(rowOf('t-backlog'), 'status', 'started'));
    expect(patchTask).toHaveBeenCalledTimes(1);
    patchTask.mockReturnValueOnce(throwError(() => new Error('network')));
    grid.onCellEditRequest(editEvent(rowOf('t-ready'), 'status', 'started'));
    expect(grid.editError()).toBe('t-ready: could not change status');
  });
});
