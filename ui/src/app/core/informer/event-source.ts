import { InjectionToken, inject } from '@angular/core';
import { AuthService } from '../auth/auth.service';
import { FetchEventSource, WatchSource } from './fetch-event-source';

export type { WatchSource } from './fetch-event-source';

/** Opens the SSE stream of a watch. Tests replace it with a fake. */
export type EventSourceFactory = (url: string) => WatchSource;

export const EVENT_SOURCE_FACTORY = new InjectionToken<EventSourceFactory>('EVENT_SOURCE_FACTORY', {
  providedIn: 'root',
  factory: () => {
    const auth = inject(AuthService);
    return (url: string) =>
      new FetchEventSource(url, (): Record<string, string> => {
        // As the auth interceptor: other origins never receive the token.
        const token = auth.token();
        return token === null || !url.startsWith('/api/') ? {} : { Authorization: `Bearer ${token.accessToken}` };
      });
  },
});
