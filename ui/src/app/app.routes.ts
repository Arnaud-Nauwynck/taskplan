import { Routes } from '@angular/router';
import { authGuard } from './core/auth/auth.guard';
import { Callback } from './login/callback';
import { Login } from './login/login';
import { Board } from './pages/board/board';
import { Dag } from './pages/dag/dag';
import { TaskDetail } from './pages/task-detail/task-detail';
import { Shell } from './shell/shell';

/** Pages without the shell (login and the OIDC callback), then everything behind the login inside the shell. */
export const routes: Routes = [
  { path: 'login', component: Login },
  { path: 'callback', component: Callback },
  {
    path: '',
    component: Shell,
    canActivate: [authGuard],
    children: [
      { path: '', pathMatch: 'full', redirectTo: 'plans/root/tasks' },
      // Lazy: AG Grid is large and only this page needs it.
      { path: 'plans/:plan/tasks', loadComponent: () => import('./pages/tasks/task-grid').then((module) => module.TaskGrid) },
      { path: 'plans/:plan/board', component: Board },
      { path: 'plans/:plan/dag', component: Dag },
      { path: 'plans/:plan/task/:id', component: TaskDetail },
      { path: 'dashboards', loadComponent: () => import('./pages/dashboards/dashboards').then((module) => module.Dashboards) },
      { path: 'agents', loadComponent: () => import('./pages/agents/agents').then((module) => module.Agents) },
      { path: 'workspaces', loadComponent: () => import('./pages/workspaces/workspaces').then((module) => module.Workspaces) },
      // Generic views of any registered type: grid from the printer columns, detail with the JSON editor.
      { path: 'resources/:type', loadComponent: () => import('./pages/resources/resource-list').then((module) => module.ResourceList) },
      { path: 'resources/:type/:id', loadComponent: () => import('./pages/resources/resource-detail').then((module) => module.ResourceDetail) },
      { path: '**', redirectTo: '' },
    ],
  },
];
