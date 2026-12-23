import { InjectionToken } from '@angular/core';

/** Opens the SSE stream of a watch. Tests replace it with a fake; the browser default is the native EventSource. */
export type EventSourceFactory = (url: string) => EventSource;

export const EVENT_SOURCE_FACTORY = new InjectionToken<EventSourceFactory>('EVENT_SOURCE_FACTORY', {
  providedIn: 'root',
  factory: () => (url: string) => new EventSource(url),
});
