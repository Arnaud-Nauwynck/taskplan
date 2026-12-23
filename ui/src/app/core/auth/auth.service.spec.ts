import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { vi } from 'vitest';
import { AuthService } from './auth.service';

function configure(): void {
  TestBed.configureTestingModule({
    providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([])],
  });
}

describe('AuthService', () => {
  let auth: AuthService;

  beforeEach(() => {
    sessionStorage.clear();
    configure();
    auth = TestBed.inject(AuthService);
  });

  afterEach(() => {
    TestBed.inject(HttpTestingController).verify();
    sessionStorage.clear();
  });

  it('is not authenticated without a token', () => {
    expect(auth.isAuthenticated()).toBe(false);
  });

  it('keeps a pasted token for the session, trimmed', () => {
    auth.loginWithToken('  tp_secret  ');
    expect(auth.isAuthenticated()).toBe(true);
    expect(auth.token()?.accessToken).toBe('tp_secret');
    expect(JSON.parse(sessionStorage.getItem('taskplan.token') ?? 'null')).toEqual({ accessToken: 'tp_secret' });
  });

  it('treats an expired token as absent', () => {
    sessionStorage.setItem('taskplan.token', JSON.stringify({ accessToken: 'old', expiresAt: Date.now() - 1000 }));
    TestBed.resetTestingModule();
    configure();
    expect(TestBed.inject(AuthService).isAuthenticated()).toBe(false);
  });

  it('rejects a callback whose state does not match and clears the pending login', async () => {
    sessionStorage.setItem(
      'taskplan.pendingLogin',
      JSON.stringify({
        state: 'expected',
        verifier: 'v',
        returnTo: '/plans/root/tasks',
        tokenEndpoint: 'https://issuer/token',
        redirectUri: 'http://localhost/callback',
        clientId: 'ui',
      }),
    );
    await expect(auth.completeOidcLogin('?code=abc&state=other')).rejects.toThrow(/state/);
    expect(sessionStorage.getItem('taskplan.pendingLogin')).toBeNull();
    expect(auth.isAuthenticated()).toBe(false);
  });

  it('exchanges the code with the verifier and stores the token', async () => {
    sessionStorage.setItem(
      'taskplan.pendingLogin',
      JSON.stringify({
        state: 's1',
        verifier: 'verifier-1',
        returnTo: '/plans/root/board',
        tokenEndpoint: 'https://issuer.test/token',
        redirectUri: 'http://localhost/callback',
        clientId: 'taskplan-ui',
      }),
    );
    const fetchSpy = vi
      .spyOn(window, 'fetch')
      .mockResolvedValue(new Response(JSON.stringify({ access_token: 'at-1', expires_in: 60 }), { status: 200 }));

    await expect(auth.completeOidcLogin('?code=c1&state=s1')).resolves.toBe('/plans/root/board');

    const body = fetchSpy.mock.calls.at(-1)?.[1]?.body as URLSearchParams;
    expect(body.get('grant_type')).toBe('authorization_code');
    expect(body.get('code')).toBe('c1');
    expect(body.get('code_verifier')).toBe('verifier-1');
    expect(body.get('client_id')).toBe('taskplan-ui');
    expect(auth.token()?.accessToken).toBe('at-1');
    expect(auth.token()?.expiresAt).toBeGreaterThan(Date.now());
  });
});
