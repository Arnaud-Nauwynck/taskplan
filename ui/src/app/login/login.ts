import { ChangeDetectionStrategy, Component, OnInit, inject, signal } from '@angular/core';
import { ActivatedRoute, Router } from '@angular/router';
import { AuthService, OidcSettings } from '../core/auth/auth.service';

/** Where to go after logging in: a path inside the app, never another site. */
export function safeReturnTo(value: string | null): string {
  return value !== null && value.startsWith('/') && !value.startsWith('//') && !value.startsWith('/login')
    ? value
    : '/';
}

/**
 * Login page. With an issuer configured on the server it offers the SSO login; the pasted-token form is always there
 * for local mode and development.
 */
@Component({
  selector: 'tp-login',
  template: `
    <section class="login">
      <h1>Log in to taskplan</h1>

      @if (oidc(); as settings) {
        <button type="button" class="sso" (click)="loginWithOidc(settings)">Log in with SSO</button>
        <p class="hint">Issuer: {{ settings.issuer }}</p>
      }

      <form (submit)="$event.preventDefault(); loginWithToken()">
        <label>
          Access token <span class="hint">(local mode and development)</span>
          <input
            type="password"
            autocomplete="off"
            [value]="token()"
            (input)="token.set($any($event.target).value)"
          />
        </label>
        <button type="submit">Use token</button>
      </form>

      @if (error()) {
        <p class="error" role="alert">{{ error() }}</p>
      }
    </section>
  `,
  styles: `
    .login {
      max-width: 28rem;
      margin: 4rem auto;
      font-family: system-ui, sans-serif;
    }
    form,
    .sso {
      display: flex;
      flex-direction: column;
      gap: 0.5rem;
      margin-top: 1rem;
    }
    input {
      padding: 0.4rem;
    }
    .hint {
      color: #5b6478;
      font-size: 0.85rem;
    }
    .error {
      color: #b42318;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Login implements OnInit {
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);
  private readonly route = inject(ActivatedRoute);

  protected readonly oidc = signal<OidcSettings | null>(null);
  protected readonly token = signal('');
  protected readonly error = signal('');
  private readonly returnTo = safeReturnTo(this.route.snapshot.queryParamMap.get('returnTo'));

  ngOnInit(): void {
    this.auth
      .loadOidcSettings()
      .then((settings) => this.oidc.set(settings))
      .catch((err: unknown) => this.error.set(messageOf(err)));
  }

  protected loginWithToken(): void {
    if (this.token().trim() === '') {
      this.error.set('paste an access token first');
      return;
    }
    this.auth.loginWithToken(this.token());
    void this.router.navigateByUrl(this.returnTo);
  }

  protected async loginWithOidc(settings: OidcSettings): Promise<void> {
    try {
      await this.auth.startOidcLogin(this.returnTo, settings);
    } catch (err) {
      this.error.set(messageOf(err));
    }
  }
}

function messageOf(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}
