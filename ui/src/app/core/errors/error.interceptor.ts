import { HttpErrorResponse, HttpInterceptorFn } from '@angular/common/http';
import { inject } from '@angular/core';
import { catchError, throwError } from 'rxjs';
import { AuthService } from '../auth/auth.service';
import { ToastService } from './toast.service';

/** The fields of an RFC 9457 problem document that the UI shows. */
interface Problem {
  title?: string;
  detail?: string;
  status?: number;
}

/**
 * Shows every failed API call as an error toast, using the problem+json title and detail when the server sent them.
 * A 401 on a request that carried a token means the token is no longer valid: the user logs in again.
 */
export const errorInterceptor: HttpInterceptorFn = (req, next) => {
  const toasts = inject(ToastService);
  const auth = inject(AuthService);
  return next(req).pipe(
    catchError((error: unknown) => {
      if (error instanceof HttpErrorResponse && req.url.startsWith('/api/')) {
        const problem = problemOf(error);
        const title = problem.title ?? (error.status === 0 ? 'Server not reachable' : `Request failed (${error.status})`);
        const detail = problem.detail ?? (error.status === 0 ? 'Check the network and that the server is running.' : '');
        toasts.error(title, detail);
        if (error.status === 401 && auth.token() !== null) {
          auth.logout();
        }
      }
      return throwError(() => error);
    }),
  );
};

function problemOf(error: HttpErrorResponse): Problem {
  const body: unknown = error.error;
  if (typeof body === 'object' && body !== null) {
    return body as Problem;
  }
  return {};
}
