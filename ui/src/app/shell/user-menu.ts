import { ChangeDetectionStrategy, Component, input, output } from '@angular/core';
import { Whoami } from '../core/auth/auth.service';

/** Top-bar user name with the caller's groups and a log out button. */
@Component({
  selector: 'tp-user-menu',
  template: `
    @if (whoami(); as who) {
      <span class="who" [title]="who.groups.join(', ')">
        {{ who.name }}
        @if (who.breakGlass) {
          <span class="badge">break-glass</span>
        }
      </span>
    }
    <button type="button" class="logout" (click)="logout.emit()">Log out</button>
  `,
  styles: `
    :host {
      display: flex;
      align-items: center;
      gap: 0.75rem;
    }
    .badge {
      margin-left: 0.3rem;
      padding: 0 0.3rem;
      border-radius: 3px;
      background: #b54708;
      font-size: 0.75rem;
    }
    .logout {
      padding: 0.3rem 0.6rem;
      border: 1px solid #4a5878;
      border-radius: 4px;
      background: none;
      color: #fff;
      cursor: pointer;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UserMenu {
  readonly whoami = input<Whoami | null>(null);
  readonly logout = output<void>();
}
