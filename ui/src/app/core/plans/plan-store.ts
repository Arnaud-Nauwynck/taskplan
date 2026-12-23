import { Injectable, computed, inject, signal } from '@angular/core';
import { firstValueFrom } from 'rxjs';
import { ApiService } from '../../api';
import { ROOT_PLAN, flattenPlanTree } from './plan-tree';

const STORAGE_KEY = 'taskplan.plans';

/**
 * The plans the selector lists: root plus the plans this browser has added. The server has no list of plans yet, so
 * each plan is checked with GET /plans/{plan} when it is added, and so are its missing ancestors.
 */
@Injectable({ providedIn: 'root' })
export class PlanStore {
  private readonly api = inject(ApiService);

  readonly known = signal<string[]>(load());
  readonly tree = computed(() => flattenPlanTree(this.known()));

  /** Adds a plan and its missing ancestors once the server confirms they exist. False when one does not. */
  async add(plan: string): Promise<boolean> {
    const path = plan.trim();
    if (path === '') {
      return false;
    }
    const segments = path.split('.');
    const prefixes = segments.map((_, index) => segments.slice(0, index + 1).join('.'));
    for (const prefix of prefixes.filter((prefix) => !this.known().includes(prefix))) {
      try {
        await firstValueFrom(this.api.getPlan(prefix));
      } catch {
        return false; // the error interceptor has already shown why
      }
      this.known.update((list) => [...list, prefix]);
      save(this.known());
    }
    return true;
  }
}

function load(): string[] {
  let stored: unknown;
  try {
    stored = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? '[]');
  } catch {
    stored = [];
  }
  const plans = Array.isArray(stored) ? stored.filter((plan): plan is string => typeof plan === 'string') : [];
  return [ROOT_PLAN, ...plans.filter((plan) => plan !== ROOT_PLAN)];
}

function save(plans: string[]): void {
  localStorage.setItem(STORAGE_KEY, JSON.stringify(plans.filter((plan) => plan !== ROOT_PLAN)));
}
