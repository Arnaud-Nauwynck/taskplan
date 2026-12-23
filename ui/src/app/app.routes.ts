import { Routes } from '@angular/router';
import { authGuard } from './core/auth/auth.guard';
import { Callback } from './login/callback';
import { Login } from './login/login';
import { Board } from './pages/board/board';
import { Dag } from './pages/dag/dag';
import { Placeholder } from './pages/placeholder';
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
      { path: 'plans/:plan/tasks', component: Placeholder, data: { title: 'Tasks' } },
      { path: 'plans/:plan/board', component: Board },
      { path: 'plans/:plan/dag', component: Dag },
      { path: 'plans/:plan/task/:id', component: TaskDetail },
      { path: 'dashboards', component: Placeholder, data: { title: 'Dashboards' } },
      { path: 'agents', component: Placeholder, data: { title: 'Agents' } },
      { path: 'workspaces', component: Placeholder, data: { title: 'Workspaces' } },
      { path: 'resources/:type', component: Placeholder, data: { title: 'Resources' } },
      { path: '**', redirectTo: '' },
    ],
  },
];
