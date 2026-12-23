import { ChangeDetectionStrategy, Component, inject, input, signal } from '@angular/core';
import { Router } from '@angular/router';
import { PlanStore } from '../core/plans/plan-store';

/** Top-bar plan switcher: the visible plans as an indented tree, plus a field to add a plan by its dotted path. */
@Component({
  selector: 'tp-plan-selector',
  templateUrl: './plan-selector.html',
  styleUrl: './plan-selector.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PlanSelector {
  private readonly router = inject(Router);
  protected readonly store = inject(PlanStore);

  readonly current = input.required<string>();

  protected readonly open = signal(false);
  protected readonly newPlan = signal('');
  protected readonly addError = signal('');

  protected toggle(): void {
    this.open.update((value) => !value);
    this.addError.set('');
  }

  protected select(plan: string): void {
    this.open.set(false);
    void this.router.navigate(['/plans', plan, 'tasks']);
  }

  protected async add(): Promise<void> {
    const plan = this.newPlan().trim();
    if (plan === '') {
      return;
    }
    const added = await this.store.add(plan);
    if (added) {
      this.newPlan.set('');
      this.addError.set('');
      this.select(plan);
    } else {
      this.addError.set(`plan ${plan} is not visible or does not exist`);
    }
  }
}
