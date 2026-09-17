/**
 * Session store tests (src/api/session.ts).
 *
 * Contract rules under test: GET /auth/me answers 401 while anonymous, login
 * posts URL-encoded credentials and rotates the CSRF token, logout always ends
 * in the anonymous state, and a 401 anywhere else flips the store into the
 * expired state through the client's unauthorized hook.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ApiError } from './client';

type FetchMock = ReturnType<typeof vi.fn>;

const USER = { id: '1', username: 'alice', displayName: 'Alice', globalRole: 'ADMIN' };

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function csrfResponse(): Response {
  return jsonResponse({ token: 'tok-1', headerName: 'X-CSRF-TOKEN' });
}

function scriptedFetch(handlers: Array<[string, (init: RequestInit) => Response]>): FetchMock {
  const fn = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    for (const [prefix, handler] of handlers) {
      if (url.startsWith(prefix)) {
        return handler(init ?? {});
      }
    }
    throw new Error(`unexpected fetch to ${url}`);
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

async function loadSessionModule() {
  vi.resetModules();
  const session = await import('./session');
  const client = await import('./client');
  const endpoints = await import('./endpoints');
  return { session, client, api: endpoints.api };
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('loadSession', () => {
  it('settles into anonymous on a 401 from /auth/me', async () => {
    scriptedFetch([['/api/v1/auth/me', () => jsonResponse({ status: 401, code: 'UNAUTHENTICATED' }, 401)]]);
    const { session } = await loadSessionModule();

    await session.loadSession();

    expect(session.getSessionSnapshot()).toEqual({ status: 'anonymous', user: null, message: null });
  });

  it('settles into authenticated with the user payload on 200', async () => {
    scriptedFetch([['/api/v1/auth/me', () => jsonResponse(USER)]]);
    const { session } = await loadSessionModule();

    await session.loadSession();

    expect(session.getSessionSnapshot()).toEqual({ status: 'authenticated', user: USER, message: null });
  });

  it('settles into unavailable with the real transport reason when the backend is down', async () => {
    scriptedFetch([
      [
        '/api/v1/auth/me',
        () => {
          throw new TypeError('fetch failed');
        },
      ],
    ]);
    const { session } = await loadSessionModule();

    await session.loadSession();

    const snapshot = session.getSessionSnapshot();
    expect(snapshot.status).toBe('unavailable');
    expect(snapshot.user).toBeNull();
    expect(snapshot.message).toContain('/api/v1');
  });
});

describe('login / logout', () => {
  it('posts URL-encoded credentials and stores the session user', async () => {
    const fetchMock = scriptedFetch([
      ['/api/v1/auth/csrf', () => csrfResponse()],
      ['/api/v1/auth/login', () => jsonResponse(USER)],
    ]);
    const { session } = await loadSessionModule();

    const user = await session.login('alice', 's3cret');

    expect(user).toEqual(USER);
    expect(session.getSessionSnapshot().status).toBe('authenticated');
    const loginCall = fetchMock.mock.calls.find((call) => String(call[0]).endsWith('/auth/login'));
    expect(loginCall).toBeDefined();
    const init = loginCall?.[1] as RequestInit;
    expect(init.method).toBe('POST');
    expect((init.headers as Record<string, string>)['Content-Type']).toBe('application/x-www-form-urlencoded');
    expect(init.body).toBe('username=alice&password=s3cret');
  });

  it('surfaces INVALID_CREDENTIALS and leaves the store untouched', async () => {
    scriptedFetch([
      ['/api/v1/auth/csrf', () => csrfResponse()],
      ['/api/v1/auth/login', () => jsonResponse({ status: 401, code: 'INVALID_CREDENTIALS', detail: 'bad' }, 401)],
    ]);
    const { session, client } = await loadSessionModule();

    const error = (await session.login('alice', 'wrong').catch((e: unknown) => e)) as ApiError;

    expect(client.isApiError(error)).toBe(true);
    expect(error.status).toBe(401);
    expect(error.code).toBe('INVALID_CREDENTIALS');
    expect(session.getSessionSnapshot().status).toBe('loading');
  });

  it('logout ends in the anonymous state', async () => {
    scriptedFetch([
      ['/api/v1/auth/me', () => jsonResponse(USER)],
      ['/api/v1/auth/csrf', () => csrfResponse()],
      ['/api/v1/auth/logout', () => new Response(null, { status: 204 })],
    ]);
    const { session } = await loadSessionModule();
    await session.loadSession();

    await session.logout();

    expect(session.getSessionSnapshot()).toEqual({ status: 'anonymous', user: null, message: null });
  });

  it('logout still ends anonymous when the session was already gone (401)', async () => {
    scriptedFetch([
      ['/api/v1/auth/csrf', () => csrfResponse()],
      ['/api/v1/auth/logout', () => jsonResponse({ status: 401, code: 'UNAUTHENTICATED' }, 401)],
    ]);
    const { session } = await loadSessionModule();

    await expect(session.logout()).resolves.toBeUndefined();
    expect(session.getSessionSnapshot().status).toBe('anonymous');
  });
});

describe('expiry and the 401 hook', () => {
  it('markSessionExpired flips a loading session to expired with an honest message', async () => {
    scriptedFetch([]);
    const { session } = await loadSessionModule();

    session.markSessionExpired();

    const snapshot = session.getSessionSnapshot();
    expect(snapshot.status).toBe('expired');
    expect(snapshot.user).toBeNull();
    expect(snapshot.message).toContain('重新登录');
  });

  it('markSessionExpired leaves an anonymous visitor anonymous', async () => {
    scriptedFetch([['/api/v1/auth/me', () => jsonResponse({ status: 401 }, 401)]]);
    const { session } = await loadSessionModule();
    await session.loadSession();

    session.markSessionExpired();

    expect(session.getSessionSnapshot().status).toBe('anonymous');
  });

  it('initSession wires the client hook: a later 401 flips authenticated -> expired', async () => {
    const fetchMock = scriptedFetch([
      ['/api/v1/auth/me', () => jsonResponse(USER)],
      ['/api/v1/projects/1', () => jsonResponse({ status: 401, code: 'UNAUTHENTICATED' }, 401)],
    ]);
    const { session, api } = await loadSessionModule();

    session.initSession();
    await vi.waitFor(() => {
      expect(session.getSessionSnapshot().status).toBe('authenticated');
    });

    await api.projects.get('1').catch(() => undefined);

    expect(session.getSessionSnapshot().status).toBe('expired');
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('notifies subscribers on every state transition', async () => {
    scriptedFetch([['/api/v1/auth/me', () => jsonResponse(USER)]]);
    const { session } = await loadSessionModule();
    const listener = vi.fn();
    const unsubscribe = session.subscribeSession(listener);

    await session.loadSession();
    session.markSessionExpired();
    unsubscribe();
    session.markSessionExpired();

    expect(listener).toHaveBeenCalledTimes(2); // authenticated, expired
  });
});
