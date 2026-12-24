import { DatePipe, JsonPipe, KeyValuePipe } from '@angular/common';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  computed,
  effect,
  inject,
  input,
  signal,
} from '@angular/core';
import { Router } from '@angular/router';
import { ApiService, Comment, Lease, Task, Taskrun } from '../../api';
import { InformerRegistry } from '../../core/informer/informer.registry';
import { ResourceStore } from '../../core/informer/resource-store';
import {
  AuditRecord,
  TASK_STATUSES,
  activityOf,
  addBlockerPatch,
  blockerProblem,
  blockersOf,
  childrenOf,
  claimOf,
  dependantsOf,
  findTask,
  notesOf,
  removeBlockerPatch,
  statusOf,
  taskrunsOf,
} from './task-detail.model';
import { renderMarkdown, taskHref } from './markdown';

/**
 * The detail page of one task: its fields and spec, outputs, claim with lease expiry, dependencies, comments and
 * appended context, taskruns and activity. Everything shown is read from the informer stores, so other browsers'
 * changes appear live; the task's own edits go out as merge patches and creates.
 */
@Component({
  selector: 'tp-task-detail',
  imports: [DatePipe, JsonPipe, KeyValuePipe],
  templateUrl: './task-detail.html',
  styleUrl: './task-detail.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class TaskDetail {
  private readonly registry = inject(InformerRegistry);
  private readonly api = inject(ApiService);
  private readonly router = inject(Router);

  /** The plan and the task id; bound from the route. */
  readonly plan = input.required<string>();
  readonly id = input.required<string>();

  readonly statuses = TASK_STATUSES;

  private readonly tasksStore = signal<ResourceStore<Task> | null>(null);
  private readonly leasesStore = signal<ResourceStore<Lease> | null>(null);
  private readonly runsStore = signal<ResourceStore<Taskrun> | null>(null);
  private readonly notesStore = signal<ResourceStore<Comment> | null>(null);

  /** The task as GET returned it, used until the informer has it (or when it lies beyond the list cap). */
  private readonly fetched = signal<Task | null>(null);
  readonly loadFailed = signal(false);

  private readonly allTasks = computed(() => this.tasksStore()?.items() ?? []);
  readonly task = computed<Task | null>(() => {
    const found = findTask(this.allTasks(), this.id());
    return found ?? this.fetched();
  });
  readonly connection = computed(() => this.tasksStore()?.status() ?? 'idle');
  private readonly taskVersion = computed(() => this.task()?.version);

  readonly blockers = computed(() => {
    const task = this.task();
    return task === null ? [] : blockersOf(task, this.allTasks());
  });
  readonly dependants = computed(() => {
    const task = this.task();
    return task === null ? [] : dependantsOf(task, this.allTasks());
  });
  readonly children = computed(() => {
    const task = this.task();
    return task === null ? [] : childrenOf(task, this.allTasks());
  });

  readonly notes = computed(() => notesOf(this.notesStore()?.items() ?? []));
  readonly runs = computed(() => {
    const task = this.task();
    return task === null ? [] : taskrunsOf(task, this.runsStore()?.items() ?? []);
  });

  /** Ticks every second so that the lease countdown moves. */
  readonly now = signal(Date.now());
  readonly claim = computed(() => {
    const task = this.task();
    return task === null ? null : claimOf(task, this.leasesStore()?.items() ?? [], this.now());
  });

  readonly activity = signal<AuditRecord[]>([]);
  readonly activityFailed = signal(false);
  /** The principal of this browser's session: only the author may edit a comment. */
  readonly principal = signal<string | null>(null);

  /** Markdown renders with the ids of the existing tasks, so that mentions of them link. */
  readonly specHtml = computed(() => this.markdown(this.task()?.spec ?? ''));
  readonly summaryHtml = computed(() => this.markdown(this.task()?.outputSummary ?? ''));

  // Edits: title, status, blockers, notes.
  readonly editingTitle = signal(false);
  readonly titleDraft = signal('');
  readonly actionError = signal<string | null>(null);
  readonly blockerDraft = signal('');
  readonly blockerError = signal<string | null>(null);
  readonly noteDraft = signal('');
  readonly contextDraft = signal('');
  readonly editingNote = signal<string | null>(null);
  readonly editDraft = signal('');

  constructor() {
    effect((onCleanup) => {
      const plan = this.plan();
      const id = this.id();
      const tasks = this.registry.subscribe<Task>({ plan, type: 'task' });
      const leases = this.registry.subscribe<Lease>({ plan, type: 'lease' });
      const runs = this.registry.subscribe<Taskrun>({ plan, type: 'taskrun' });
      const notes = this.registry.subscribe<Comment>({ plan, type: 'comment', labelSelector: `task=${id}` });
      this.tasksStore.set(tasks.store);
      this.leasesStore.set(leases.store);
      this.runsStore.set(runs.store);
      this.notesStore.set(notes.store);
      onCleanup(() => {
        tasks.release();
        leases.release();
        runs.release();
        notes.release();
      });
    });

    effect((onCleanup) => {
      const plan = this.plan();
      const id = this.id();
      this.fetched.set(null);
      this.loadFailed.set(false);
      const sub = this.api.getTask(plan, id).subscribe({
        next: (task) => this.fetched.set(task),
        error: () => this.loadFailed.set(true),
      });
      onCleanup(() => sub.unsubscribe());
    });

    // The activity log is read again whenever the task changes, so field edits show up in it.
    effect((onCleanup) => {
      const plan = this.plan();
      const id = this.id();
      this.taskVersion();
      const sub = this.api.listAudit({ type: 'task', plan, id }).subscribe({
        next: (page) => {
          this.activityFailed.set(false);
          this.activity.set(activityOf((page['items'] as AuditRecord[] | undefined) ?? []));
        },
        error: () => this.activityFailed.set(true),
      });
      onCleanup(() => sub.unsubscribe());
    });

    this.api.whoami().subscribe({
      next: (who) => this.principal.set(typeof who['principal'] === 'string' ? who['principal'] : null),
      error: () => this.principal.set(null),
    });

    const timer = setInterval(() => this.now.set(Date.now()), 1000);
    inject(DestroyRef).onDestroy(() => clearInterval(timer));
  }

  statusOf(task: Task): string {
    return statusOf(task);
  }

  /** The route of another task in this plan. */
  linkTo(id: string): string {
    return taskHref(this.plan(), id);
  }

  /** The HTML of a comment or context body. */
  markdownOf(body: string): string {
    return this.markdown(body);
  }

  /** Clicks on a task link stay in the app instead of reloading the page. */
  onTaskLinkClick(event: MouseEvent): void {
    const target = event.target instanceof Element ? event.target.closest('a[data-task]') : null;
    if (target === null) {
      return;
    }
    const id = target.getAttribute('data-task');
    if (id !== null) {
      event.preventDefault();
      void this.router.navigateByUrl(taskHref(this.plan(), id));
    }
  }

  // Fields

  startEditTitle(task: Task): void {
    this.titleDraft.set(task.title);
    this.editingTitle.set(true);
  }

  saveTitle(task: Task): void {
    const title = this.titleDraft().trim();
    if (title === '' || title === task.title) {
      this.editingTitle.set(false);
      return;
    }
    this.patch(task, { title }, () => this.editingTitle.set(false));
  }

  setStatus(task: Task, value: string): void {
    const status = (TASK_STATUSES as readonly string[]).includes(value) ? value : null;
    if (status === null || status === statusOf(task)) {
      return;
    }
    if (status === 'completed' || status === 'canceled') {
      // Closing needs the close fields, which the board asks for: point to it rather than close without them.
      this.actionError.set('Close the task from the board, which asks for its output.');
      return;
    }
    this.patch(task, { status });
  }

  // Dependencies

  addBlocker(task: Task): void {
    const candidate = this.blockerDraft().trim();
    const problem = blockerProblem(task, candidate, this.allTasks());
    this.blockerError.set(problem);
    if (problem !== null) {
      return;
    }
    this.api.patchTask(task.plan, task.id, addBlockerPatch(task, candidate)).subscribe({
      next: () => {
        this.blockerDraft.set('');
        this.blockerError.set(null);
      },
      error: () => this.blockerError.set(`Could not add ${candidate} as a blocker`),
    });
  }

  removeBlocker(task: Task, blocker: string): void {
    this.patch(task, removeBlockerPatch(task, blocker));
  }

  // Notes

  /** Adds a comment or an appended context entry to the task. */
  addNote(task: Task, kind: 'comment' | 'context'): void {
    const draft = kind === 'comment' ? this.noteDraft : this.contextDraft;
    const body = draft().trim();
    if (body === '') {
      return;
    }
    // A note is kept in the task's plan, so that every plan that sees the task sees it.
    this.api.createComment(task.plan, { task: task.id, kind, body }).subscribe({
      next: () => draft.set(''),
    });
  }

  canEdit(comment: Comment): boolean {
    return this.principal() !== null && comment.createdBy === this.principal();
  }

  startEditNote(comment: Comment): void {
    this.editDraft.set(comment.body);
    this.editingNote.set(comment.id);
  }

  saveNote(comment: Comment): void {
    const body = this.editDraft().trim();
    if (body === '') {
      return;
    }
    this.api.patchComment(comment.plan, comment.id, { body }).subscribe({
      next: () => this.editingNote.set(null),
    });
  }

  // Shared

  setDraft(draft: { set(value: string): void }, event: Event): void {
    draft.set((event.target as HTMLInputElement | HTMLTextAreaElement).value);
  }

  /** Sends a merge patch to the task; the stores show the result, and the error toast shows a refusal. */
  private patch(task: Task, body: Record<string, unknown>, done?: () => void): void {
    this.actionError.set(null);
    this.api.patchTask(task.plan, task.id, body).subscribe({
      next: () => done?.(),
      error: () => this.actionError.set(`Could not update ${task.id}`),
    });
  }

  private markdown(source: string): string {
    return renderMarkdown(source, { plan: this.plan(), taskIds: this.allTasks().map((task) => task.id) });
  }
}
