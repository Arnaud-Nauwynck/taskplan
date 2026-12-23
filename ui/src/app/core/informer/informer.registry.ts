import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { API_BASE } from '../../api';
import { EVENT_SOURCE_FACTORY } from './event-source';
import { ResourceQuery, ResourceStore, StoredResource } from './resource-store';

/** A view's hold on a store: release it when the view goes away. */
export interface ResourceSubscription<T extends StoredResource> {
  readonly store: ResourceStore<T>;
  /** Drops this hold; the store stops when its last hold is released. Calling it again does nothing. */
  release(): void;
}

interface Shared {
  store: ResourceStore<StoredResource>;
  holds: number;
}

/**
 * Shares one store, and so one list and one watch, between every view that asks for the same (plan, type,
 * labelSelector). Reference-counted: the store starts with its first hold and stops with its last.
 */
@Injectable({ providedIn: 'root' })
export class InformerRegistry {
  private readonly http = inject(HttpClient);
  private readonly apiBase = inject(API_BASE);
  private readonly openEventSource = inject(EVENT_SOURCE_FACTORY);
  private readonly shared = new Map<string, Shared>();

  subscribe<T extends StoredResource>(query: ResourceQuery): ResourceSubscription<T> {
    const key = keyOf(query);
    let entry = this.shared.get(key);
    if (entry === undefined) {
      const store = new ResourceStore<StoredResource>(query, {
        http: this.http,
        apiBase: this.apiBase,
        openEventSource: this.openEventSource,
      });
      entry = { store, holds: 0 };
      this.shared.set(key, entry);
      store.start();
    }
    const held = entry;
    held.holds++;
    let released = false;
    return {
      store: held.store as unknown as ResourceStore<T>,
      release: () => {
        if (released) {
          return;
        }
        released = true;
        held.holds--;
        if (held.holds === 0 && this.shared.get(key) === held) {
          this.shared.delete(key);
          held.store.stop();
        }
      },
    };
  }

  /** Number of stores alive; for tests and diagnostics. */
  get size(): number {
    return this.shared.size;
  }
}

function keyOf(query: ResourceQuery): string {
  return JSON.stringify([query.plan, query.type, query.labelSelector ?? '']);
}
