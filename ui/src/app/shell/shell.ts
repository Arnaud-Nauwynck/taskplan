import { ChangeDetectionStrategy, Component, computed, inject, signal } from '@angular/core';
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop';
import { NavigationEnd, Router, RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router';
import { filter, map } from 'rxjs';
import { AuthService, Whoami } from '../core/auth/auth.service';
import { ROOT_PLAN } from '../core/plans/plan-tree';
import { PlanSelector } from './plan-selector';
import { ToastHost } from './toast-host';
import { UserMenu } from './user-menu';

/** The plan named in a URL such as /plans/a.b/tasks; root when the page is not plan-scoped. */
export function planFromUrl(url: string): string {
  const match = /^\/plans\/([^/?#]+)/.exec(url);
  return match ? decodeURIComponent(match[1]) : ROOT_PLAN;
}

/** Top bar (plan selector, user menu) and side navigation around the pages. */
@Component({
  selector: 'tp-shell',
  imports: [RouterOutlet, RouterLink, RouterLinkActive, PlanSelector, UserMenu, ToastHost],
  templateUrl: './shell.html',
  styleUrl: './shell.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Shell {
  private readonly router = inject(Router);
  private readonly auth = inject(AuthService);

  /** The plan of the page on screen; the selector and plan-scoped links follow it. */
  readonly plan = toSignal(
    this.router.events.pipe(
      filter((event) => event instanceof NavigationEnd),
      map((event) => planFromUrl(event.urlAfterRedirects)),
    ),
    { initialValue: planFromUrl(this.router.url) },
  );

  readonly whoami = signal<Whoami | null>(null);

  readonly navItems = computed(() => {
    const plan = this.plan();
    return [
      { label: 'Tasks', link: ['/plans', plan, 'tasks'] },
      { label: 'Board', link: ['/plans', plan, 'board'] },
      { label: 'DAG', link: ['/plans', plan, 'dag'] },
      { label: 'Dashboards', link: ['/dashboards'] },
      { label: 'Agents', link: ['/agents'] },
      { label: 'Workspaces', link: ['/workspaces'] },
      { label: 'Resources', link: ['/resources', 'task'] },
    ];
  });

  constructor() {
    this.auth
      .whoami()
      .pipe(takeUntilDestroyed())
      .subscribe({ next: (who) => this.whoami.set(who), error: () => this.whoami.set(null) });
  }

  logout(): void {
    this.auth.logout();
  }
}
