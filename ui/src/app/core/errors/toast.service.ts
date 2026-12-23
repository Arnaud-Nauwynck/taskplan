import { Injectable, signal } from '@angular/core';

export interface Toast {
  id: number;
  title: string;
  detail: string;
}

const AUTO_DISMISS_MS = 10_000;

/** Error notices shown in the corner of the screen until dismissed. */
@Injectable({ providedIn: 'root' })
export class ToastService {
  readonly toasts = signal<Toast[]>([]);
  private nextId = 1;

  error(title: string, detail = ''): void {
    const toast: Toast = { id: this.nextId++, title, detail };
    this.toasts.update((list) => [...list, toast]);
    setTimeout(() => this.dismiss(toast.id), AUTO_DISMISS_MS);
  }

  dismiss(id: number): void {
    this.toasts.update((list) => list.filter((toast) => toast.id !== id));
  }
}
