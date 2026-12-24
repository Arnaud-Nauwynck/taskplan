import { ChangeDetectionStrategy, Component, computed, effect, inject, input, signal } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { ApiService } from '../../api';
import { GenericResource, ResourceApi, problemDetail } from './resource-api';
import {
  Rule,
  TypeDefinition,
  bodyOf,
  canVerb,
  mergePatchOf,
  parseBody,
  typeDefinitionOf,
  validateAgainstSchema,
} from './resource.model';

/**
 * Detail of one resource of any registered type: the server-owned fields are shown read-only, the body is a JSON
 * editor. Save sends only what changed, as a merge-patch guarded by the version read; delete asks first. Both are
 * offered only when the principal's rules allow them, and the server checks them again.
 */
@Component({
  selector: 'tp-resource-detail',
  imports: [RouterLink],
  template: `
    <header>
      <p><a [routerLink]="['/resources', type()]" [queryParams]="{ plan: plan() }">← {{ type() }}</a></p>
      <h1>{{ type() }} <code>{{ id() }}</code></h1>
      <p>Plan <code>{{ plan() }}</code></p>
    </header>

    @if (loadError(); as message) {
      <p class="problem" role="alert">{{ message }}</p>
    } @else if (resource(); as current) {
      <dl class="system">
        <dt>version</dt>
        <dd>{{ current.version }}</dd>
        <dt>created</dt>
        <dd>{{ current['createdTime'] }} by {{ current['createdBy'] }}</dd>
        <dt>updated</dt>
        <dd>{{ current['updatedTime'] }} by {{ current['updatedBy'] }}</dd>
      </dl>

      <label class="body">
        Body (JSON)
        <textarea
          rows="18"
          data-testid="resource-body"
          [value]="text()"
          [readOnly]="!canPatch()"
          (input)="text.set($any($event.target).value)"
        ></textarea>
      </label>

      @if (saveError(); as message) {
        <p class="problem" role="alert">{{ message }}</p>
      }
      @if (saveMessage(); as message) {
        <p class="saved" role="status">{{ message }}</p>
      }

      <div class="actions">
        @if (canPatch()) {
          <button type="button" data-testid="resource-save" (click)="save()">Save</button>
          <button type="button" (click)="revert()">Revert</button>
        }
        @if (canDelete()) {
          <button type="button" class="danger" data-testid="resource-delete" (click)="remove()">Delete</button>
        }
      </div>
    } @else {
      <p>Loading…</p>
    }
  `,
  styles: `
    header p {
      margin: 0.25rem 0;
    }

    .system {
      display: grid;
      gap: 0.25rem 1rem;
      grid-template-columns: max-content 1fr;
    }

    .system dt {
      color: #5b6478;
    }

    .system dd {
      margin: 0;
    }

    .body {
      display: flex;
      flex-direction: column;
      gap: 0.25rem;
      margin-top: 1rem;
    }

    .body textarea {
      font-family: ui-monospace, monospace;
      width: 100%;
    }

    .actions {
      display: flex;
      gap: 0.5rem;
      margin-top: 0.75rem;
    }

    .problem {
      color: #b42318;
    }

    .saved {
      color: #1d7f3e;
    }

    .danger {
      color: #b42318;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ResourceDetail {
  private readonly api = inject(ApiService);
  private readonly resources = inject(ResourceApi);
  private readonly router = inject(Router);

  readonly type = input.required<string>();
  readonly id = input.required<string>();
  /** The plan the resource lives in; bound from the `plan` query parameter. */
  readonly plan = input<string>('root');

  private readonly rules = signal<Rule[]>([]);
  readonly canPatch = computed(() => canVerb(this.rules(), 'patch', this.type()));
  readonly canDelete = computed(() => canVerb(this.rules(), 'delete', this.type()));

  private readonly definition = signal<TypeDefinition | null>(null);
  readonly resource = signal<GenericResource | null>(null);
  readonly loadError = signal<string | null>(null);
  /** The body as last read from the server; a save is the difference from it. */
  private baseline: Record<string, unknown> = {};
  /** The editor's text. */
  readonly text = signal('');
  readonly saveError = signal<string | null>(null);
  readonly saveMessage = signal<string | null>(null);

  constructor() {
    this.api.whoami().subscribe({
      next: (who) => this.rules.set(Array.isArray(who['rules']) ? (who['rules'] as Rule[]) : []),
      error: () => this.rules.set([]),
    });

    effect((onCleanup) => {
      const type = this.type();
      const sub = this.resources.getType(type).subscribe({
        next: (resource) => this.definition.set(typeDefinitionOf(resource)),
        error: () => this.definition.set({ id: type, scope: 'plan', idStrategy: 'name', printerColumns: [] }),
      });
      onCleanup(() => sub.unsubscribe());
    });

    effect((onCleanup) => {
      const plan = this.plan();
      const type = this.type();
      const id = this.id();
      this.loadError.set(null);
      const sub = this.resources.get(plan, type, id).subscribe({
        next: (resource) => this.show(resource),
        error: (error: unknown) => {
          this.resource.set(null);
          this.loadError.set(problemDetail(error, `${type} ${id} not found in plan ${plan}`));
        },
      });
      onCleanup(() => sub.unsubscribe());
    });
  }

  /** Reverts the editor to the last saved body. */
  revert(): void {
    this.text.set(this.bodyText(this.baseline));
    this.saveError.set(null);
    this.saveMessage.set(null);
  }

  /** Sends the difference between the saved body and the edited one as a merge-patch guarded by the version read. */
  save(): void {
    const current = this.resource();
    if (current === null) {
      return;
    }
    this.saveMessage.set(null);
    const parsed = parseBody(this.text());
    if ('error' in parsed) {
      this.saveError.set(parsed.error);
      return;
    }
    const edited = bodyOf(parsed.value);
    const errors = validateAgainstSchema(this.definition()?.schema, edited);
    if (errors.length > 0) {
      this.saveError.set(errors.join('; '));
      return;
    }
    const patch = mergePatchOf(this.baseline, edited);
    if (patch === null) {
      this.saveError.set(null);
      this.saveMessage.set('Nothing to save.');
      return;
    }
    this.saveError.set(null);
    this.resources.patch(current.plan ?? this.plan(), this.type(), this.id(), patch, current.version).subscribe({
      next: (saved) => {
        this.show(saved);
        this.saveMessage.set('Saved.');
      },
      // The edit stays in the editor; on a version conflict Revert takes the stored body, and a reload would lose it.
      error: (error: unknown) => this.saveError.set(problemDetail(error, 'could not save the resource')),
    });
  }

  /** Deletes the resource after a confirmation, then returns to the list of its type. */
  remove(): void {
    const owner = this.resource()?.plan ?? this.plan();
    if (!window.confirm(`Delete ${this.type()} ${this.id()} in plan ${owner}?`)) {
      return;
    }
    this.resources.delete(owner, this.type(), this.id()).subscribe({
      next: () => void this.router.navigate(['/resources', this.type()], { queryParams: { plan: this.plan() } }),
      error: (error: unknown) => this.saveError.set(problemDetail(error, 'could not delete the resource')),
    });
  }

  private show(resource: GenericResource): void {
    this.resource.set(resource);
    this.baseline = bodyOf(resource);
    this.text.set(this.bodyText(this.baseline));
  }

  private bodyText(body: Record<string, unknown>): string {
    return JSON.stringify(body, null, 2);
  }
}
