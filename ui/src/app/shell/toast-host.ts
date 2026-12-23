import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { ToastService } from '../core/errors/toast.service';

/** Shows the error toasts in the bottom right corner. */
@Component({
  selector: 'tp-toast-host',
  template: `
    <div class="toasts" role="alert" aria-live="assertive">
      @for (toast of toasts.toasts(); track toast.id) {
        <div class="toast">
          <div class="text">
            <strong>{{ toast.title }}</strong>
            @if (toast.detail) {
              <p>{{ toast.detail }}</p>
            }
          </div>
          <button type="button" aria-label="Dismiss" (click)="toasts.dismiss(toast.id)">×</button>
        </div>
      }
    </div>
  `,
  styles: `
    .toasts {
      position: fixed;
      right: 1rem;
      bottom: 1rem;
      display: flex;
      flex-direction: column;
      gap: 0.5rem;
      max-width: 26rem;
      z-index: 100;
    }
    .toast {
      display: flex;
      gap: 0.75rem;
      padding: 0.75rem 1rem;
      border-left: 4px solid #b42318;
      border-radius: 4px;
      background: #fff;
      box-shadow: 0 4px 12px rgb(0 0 0 / 20%);
    }
    .text {
      flex: 1;
    }
    p {
      margin: 0.25rem 0 0;
      white-space: pre-wrap;
    }
    button {
      border: 0;
      background: none;
      font-size: 1.1rem;
      cursor: pointer;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ToastHost {
  protected readonly toasts = inject(ToastService);
}
