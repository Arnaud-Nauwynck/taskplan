import { HttpClient } from '@angular/common/http';
import { Injectable, computed, inject, signal } from '@angular/core';
import { Router } from '@angular/router';
import { Observable } from 'rxjs';
import { newPkcePair, randomString } from './pkce';

/** The public OpenID Connect client of the UI, from GET /api/v1/oidc (absent when no issuer is configured). */
export interface OidcSettings {
  issuer: string;
  clientId: string;
}

/** The access token the UI sends as a bearer token; expiresAt is unset for a pasted token. */
export interface StoredToken {
  accessToken: string;
  expiresAt?: number;
}

/** GET /api/v1/whoami: what the caller is and may do. */
export interface Whoami {
  principal: string;
  kind: string;
  name: string;
  groups: string[];
  breakGlass: boolean;
  rules: { types: string[]; verbs: string[] }[];
}

/** The login attempt in progress, kept across the redirect to the identity provider. */
interface PendingLogin {
  state: string;
  verifier: string;
  returnTo: string;
  tokenEndpoint: string;
  redirectUri: string;
  clientId: string;
}

const TOKEN_KEY = 'taskplan.token';
const PENDING_KEY = 'taskplan.pendingLogin';
const CALLBACK_PATH = '/callback';

/**
 * Login state of the UI. Two ways in: OpenID Connect authorization code with PKCE when the server has an issuer
 * configured, or a pasted access token (local mode and development). The token is kept in sessionStorage.
 */
@Injectable({ providedIn: 'root' })
export class AuthService {
  private readonly http = inject(HttpClient);
  private readonly router = inject(Router);

  private oidcLoaded?: Promise<OidcSettings | null>;

  readonly token = signal<StoredToken | null>(readToken());
  readonly isAuthenticated = computed(() => {
    const token = this.token();
    return token !== null && (token.expiresAt === undefined || token.expiresAt > Date.now());
  });

  /** The OIDC client settings, fetched once. Resolves to null when the server has no issuer (404). */
  loadOidcSettings(): Promise<OidcSettings | null> {
    this.oidcLoaded ??= fetchOidcSettings();
    return this.oidcLoaded;
  }

  /** Stores a token the user pasted; used in local mode and for development. */
  loginWithToken(accessToken: string): void {
    this.storeToken({ accessToken: accessToken.trim() });
  }

  /** Redirects to the identity provider's authorization endpoint; the callback page finishes the login. */
  async startOidcLogin(returnTo: string, settings: OidcSettings): Promise<void> {
    const metadata = await discover(settings.issuer);
    const pkce = await newPkcePair();
    const redirectUri = new URL(CALLBACK_PATH, window.location.origin).toString();
    const pending: PendingLogin = {
      state: randomString(32),
      verifier: pkce.verifier,
      returnTo,
      tokenEndpoint: metadata.token_endpoint,
      redirectUri,
      clientId: settings.clientId,
    };
    sessionStorage.setItem(PENDING_KEY, JSON.stringify(pending));

    const url = new URL(metadata.authorization_endpoint);
    url.search = new URLSearchParams({
      response_type: 'code',
      client_id: settings.clientId,
      redirect_uri: redirectUri,
      scope: 'openid profile email',
      state: pending.state,
      code_challenge: pkce.challenge,
      code_challenge_method: 'S256',
    }).toString();
    window.location.assign(url.toString());
  }

  /**
   * Finishes the authorization code flow with the query string of the callback: checks the state, exchanges the code
   * with the verifier, stores the token. Resolves to the path to return to.
   */
  async completeOidcLogin(search: string): Promise<string> {
    const params = new URLSearchParams(search);
    const pending = readPending();
    sessionStorage.removeItem(PENDING_KEY);
    const error = params.get('error');
    if (error) {
      throw new Error(`${error}: ${params.get('error_description') ?? 'the login was refused'}`);
    }
    if (!pending) {
      throw new Error('no login in progress; start the login again');
    }
    if (params.get('state') !== pending.state) {
      throw new Error('the login response does not match the request (state)');
    }
    const code = params.get('code');
    if (!code) {
      throw new Error('the login response has no authorization code');
    }

    const response = await fetch(pending.tokenEndpoint, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' },
      body: new URLSearchParams({
        grant_type: 'authorization_code',
        code,
        redirect_uri: pending.redirectUri,
        client_id: pending.clientId,
        code_verifier: pending.verifier,
      }),
    });
    if (!response.ok) {
      throw new Error(`the token request failed with HTTP ${response.status}`);
    }
    const body = (await response.json()) as { access_token?: string; expires_in?: number };
    if (!body.access_token) {
      throw new Error('the token response has no access_token');
    }
    this.storeToken({
      accessToken: body.access_token,
      expiresAt: body.expires_in ? Date.now() + body.expires_in * 1000 : undefined,
    });
    return pending.returnTo;
  }

  /** Who the current token belongs to. */
  whoami(): Observable<Whoami> {
    return this.http.get<Whoami>('/api/v1/whoami');
  }

  /** Forgets the token and shows the login page. */
  logout(): void {
    this.storeToken(null);
    void this.router.navigate(['/login']);
  }

  private storeToken(token: StoredToken | null): void {
    if (token === null) {
      sessionStorage.removeItem(TOKEN_KEY);
    } else {
      sessionStorage.setItem(TOKEN_KEY, JSON.stringify(token));
    }
    this.token.set(token);
  }
}

function readToken(): StoredToken | null {
  const raw = sessionStorage.getItem(TOKEN_KEY);
  if (raw === null) {
    return null;
  }
  try {
    const token = JSON.parse(raw) as StoredToken;
    return typeof token.accessToken === 'string' ? token : null;
  } catch {
    return null;
  }
}

function readPending(): PendingLogin | null {
  const raw = sessionStorage.getItem(PENDING_KEY);
  return raw === null ? null : (JSON.parse(raw) as PendingLogin);
}

async function fetchOidcSettings(): Promise<OidcSettings | null> {
  // Plain fetch: the endpoint is public, and a 404 means "no login" rather than an error to show.
  const response = await fetch('/api/v1/oidc', { headers: { Accept: 'application/json' } });
  if (response.status === 404) {
    return null;
  }
  if (!response.ok) {
    throw new Error(`cannot read the login settings (HTTP ${response.status})`);
  }
  return (await response.json()) as OidcSettings;
}

interface DiscoveryDocument {
  authorization_endpoint: string;
  token_endpoint: string;
}

async function discover(issuer: string): Promise<DiscoveryDocument> {
  const url = `${issuer.replace(/\/+$/, '')}/.well-known/openid-configuration`;
  const response = await fetch(url, { headers: { Accept: 'application/json' } });
  if (!response.ok) {
    throw new Error(`cannot read the identity provider configuration (HTTP ${response.status})`);
  }
  return (await response.json()) as DiscoveryDocument;
}
