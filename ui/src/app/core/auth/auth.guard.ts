import { inject } from '@angular/core';
import { CanActivateFn, Router, UrlTree } from '@angular/router';
import { AuthService } from './auth.service';

/**
 * Lets the user through when a token is present. Otherwise starts the OIDC login when the server has an issuer, or
 * sends the user to the login page to paste a token.
 */
export const authGuard: CanActivateFn = async (_route, state): Promise<boolean | UrlTree> => {
  const auth = inject(AuthService);
  const router = inject(Router);
  if (auth.isAuthenticated()) {
    return true;
  }
  const settings = await auth.loadOidcSettings();
  if (settings) {
    await auth.startOidcLogin(state.url, settings);
    return false;
  }
  return router.createUrlTree(['/login'], { queryParams: { returnTo: state.url } });
};
