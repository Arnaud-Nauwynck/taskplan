import { KeyValuePipe } from '@angular/common';
import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal } from '@angular/core';
import { ApiService, Lease, Task, View } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceStore } from '../../core/informer/resource-store';
import {
  COLUMN_TITLES,
  CloseForm,
  CloseReason,
  STATUS_COLUMNS,
  StatusColumn,
  claimedTaskIds,
  closeProblems,
  emptyCloseForm,
  groupByColumn,
  isReady,
  movePatch,
} from './board.model';

/** A drop into a closing column waiting for the close dialog. */
interface PendingClose {
  task: Task;
  target: StatusColumn;
}

/**
 * Kanban board of the tasks of one plan: a column per status category. Dragging a card to another column changes its
 * status with a merge-patch; moving into completed or canceled first asks for the close fields.
 */
@Component({
  selector: 'tp-board',
  imports: [KeyValuePipe],
  templateUrl: './board.html',
  styleUrl: './board.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Board {
  private readonly registry = inject(InformerRegistry);
  private readonly api = inject(ApiService);

  /** The plan whose tasks are shown; bound from the route. */
  readonly plan = input.required<string>();

  readonly columns = STATUS_COLUMNS;
  readonly titles = COLUMN_TITLES;

  private readonly taskStore = signal<ResourceStore<Task> | null>(null);
  private readonly leaseStore = signal<ResourceStore<Lease> | null>(null);
  readonly connection = computed(() => this.taskStore()?.status() ?? 'idle');
  /** Saved views of the plan whose target is tasks, and the one applied to the board (if any). */
  readonly views = signal<View[]>([]);
  readonly activeView = signal<string | null>(null);
  readonly viewError = signal<string | null>(null);
  /** Label selector sent to the server for the task list; set by the applied view. */
  readonly labelSelector = signal('');

  private readonly tasks = computed(() => this.taskStore()?.items() ?? []);
  private readonly claimed = computed(() => claimedTaskIds(this.leaseStore()?.items() ?? []));

  readonly filterText = signal('');
  readonly grouped = computed(() => groupByColumn(this.tasks(), this.filterText()));
  readonly claimedIds = this.claimed;
  readonly ready = isReady;

  /** The card being dragged, and the close dialog when a drop needs one. */
  private dragged: Task | null = null;
  readonly pendingClose = signal<PendingClose | null>(null);
  closeForm: CloseForm = emptyCloseForm();
  /** Set when the last move failed, so the user sees why the card did not move. */
  readonly moveError = signal<string | null>(null);

  readonly closeReasons: CloseReason[] = ['done', 'wontdo', 'duplicate'];

  constructor() {
    // Follow the plan from the route: release the previous plan's stores, open the new ones.
    // The task store also follows the label selector of the applied view.
    effect((onCleanup) => {
      const plan = this.plan();
      const labelSelector = this.labelSelector();
      const tasks = this.registry.subscribe<Task>({ plan, type: 'task', labelSelector: labelSelector || undefined });
      this.taskStore.set(tasks.store);
      onCleanup(() => tasks.release());
    });
    effect((onCleanup) => {
      const plan = this.plan();
      const leases = this.registry.subscribe<Lease>({ plan, type: 'lease' });
      this.leaseStore.set(leases.store);
      onCleanup(() => leases.release());
    });
    // Load the saved views of the plan again whenever the plan changes.
    effect(() => {
      this.loadViews(this.plan());
    });
  }

  /** Lists the task views visible from the plan (its own and its ancestors'). */
  private loadViews(plan: string): void {
    this.api.listViews(plan, { inherit: true }).subscribe({
      next: (list) => this.views.set(list.items.filter((view) => view.targetType === 'task')),
      error: () => this.views.set([]),
    });
  }

  /** Applies a saved view: its search text and label selector replace the current ones. */
  applyView(name: string): void {
    const view = this.views().find((candidate) => candidate.id === name);
    if (view === undefined) {
      this.activeView.set(null);
      this.labelSelector.set('');
      this.filterText.set('');
      return;
    }
    this.activeView.set(view.id);
    this.labelSelector.set(view.labelSelector ?? '');
    this.filterText.set(view.q ?? '');
  }

  /** Saves the current search text and label selector as a view of tasks shown as a board. */
  saveView(name: string, shared: boolean): void {
    const id = name.trim();
    if (id === '') {
      return;
    }
    this.viewError.set(null);
    this.api
      .createView(this.plan(), {
        id,
        targetType: 'task',
        labelSelector: this.labelSelector() || undefined,
        q: this.filterText() || undefined,
        display: 'board',
        shared,
      })
      .subscribe({
        next: (view) => {
          this.loadViews(this.plan());
          this.activeView.set(view.id);
        },
        // The error interceptor shows the server's reason as a toast (e.g. an invalid selector or a duplicate name).
        error: () => this.viewError.set(`Could not save view ${id}`),
      });
  }

  columnTitle(column: StatusColumn): string {
    return this.titles[column];
  }

  onDragStart(task: Task): void {
    this.dragged = task;
  }

  onDragEnd(): void {
    this.dragged = null;
  }

  /** Accepts the drop only when the card is dragged over another column. */
  onDragOver(event: DragEvent, column: StatusColumn): void {
    if (this.dragged !== null && this.dragged.status !== column) {
      event.preventDefault();
    }
  }

  onDrop(event: DragEvent, column: StatusColumn): void {
    event.preventDefault();
    const task = this.dragged;
    this.dragged = null;
    if (task === null || task.status === column) {
      return;
    }
    if (column === 'completed' || column === 'canceled') {
      this.closeForm = emptyCloseForm();
      this.pendingClose.set({ task, target: column });
      return;
    }
    this.move(task, column, null);
  }

  /** The dialog's problems, shown next to the fields and used to enable the submit button. */
  closeProblems(): string[] {
    return closeProblems(this.closeForm);
  }

  confirmClose(): void {
    const pending = this.pendingClose();
    if (pending === null || this.closeProblems().length > 0) {
      return;
    }
    this.move(pending.task, pending.target, this.closeForm);
  }

  cancelClose(): void {
    this.pendingClose.set(null);
    this.closeForm = emptyCloseForm();
  }

  setFilter(value: string): void {
    this.filterText.set(value);
    this.activeView.set(null);
  }

  /** Sets one field of the close dialog from its input. */
  setCloseField(field: 'duplicateOf' | 'outputSummary' | 'outputFiles', value: string): void {
    this.closeForm = { ...this.closeForm, [field]: value };
  }

  setCloseReason(value: string): void {
    this.closeForm = { ...this.closeForm, closeReason: (this.closeReasons as string[]).includes(value) ? (value as CloseReason) : null };
  }

  private move(task: Task, target: StatusColumn, form: CloseForm | null): void {
    this.moveError.set(null);
    // An inherited task is written through the plan that owns it.
    this.api.patchTask(task.plan, task.id, movePatch(target, form)).subscribe({
      next: () => {
        this.pendingClose.set(null);
        this.closeForm = emptyCloseForm();
      },
      // The error interceptor shows the server's reason as a toast; the dialog stays open so the fields can be fixed.
      error: () => this.moveError.set(`Could not move ${task.id} to ${target}`),
    });
  }
}
