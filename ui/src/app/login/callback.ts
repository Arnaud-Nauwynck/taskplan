import { ChangeDetectionStrategy, Component, OnInit, inject, signal } from '@angular/core';
import { Router, RouterLink } from '@angular/router';
import { AuthService } from '../core/auth/auth.service';

/** Landing page of the identity provider: finishes the OIDC login and goes back to the page the user asked for. */
@Component({
  selector: 'tp-callback',
  imports: [RouterLink],
  template: `
    @if (error(); as message) {
      <section class="callback">
        <h1>Log in failed</h1>
        <p class="error" role="alert">{{ message }}</p>
        <a routerLink="/login">Back to the login page</a>
      </section>
    } @else {
      <p class="callback">Signing in…</p>
    }
  `,
  styles: `
    .callback {
      max-width: 28rem;
      margin: 4rem auto;
      font-family: system-ui, sans-serif;
    }
    .error {
      color: #b42318;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Callback implements OnInit {
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);

  protected readonly error = signal('');

  ngOnInit(): void {
    this.auth
      .completeOidcLogin(window.location.search)
      .then((returnTo) => this.router.navigateByUrl(returnTo, { replaceUrl: true }))
      .catch((err: unknown) => this.error.set(err instanceof Error ? err.message : String(err)));
  }
}
