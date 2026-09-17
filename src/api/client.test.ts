/**
 * Contract tests for the same-origin HTTP layer (src/api/client.ts).
 *
 * These lock the browser-side rules that must mirror the frozen contract:
 * the /api/v1 base path, session cookie + CSRF on writes, one CSRF retry on a
 * rotated token, If-Match / Idempotency-Key as explicit preconditions,
 * ProblemDetail -> ApiError mapping, and the 401 session-expiry hook.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';

type FetchMock = ReturnType<typeof vi.fn>;

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

function scriptedFetch(responder: (url: string, init: RequestInit) => Response): FetchMock {
  const fn = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) =>
    responder(String(input), init ?? {}),
  );
  vi.stubGlobal('fetch', fn);
  return fn;
}

function sentHeaders(init: RequestInit): Record<string, string> {
  return (init.headers ?? {}) as Record<string, string>;
}

async function loadClient() {
  vi.resetModules();
  return await import('./client');
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('base path and session cookie', () => {
  it('fixes the browser to the same-origin /api/v1 prefix', async () => {
    const client = await loadClient();
    expect(client.API_BASE).toBe('/api/v1');
  });

  it('GET goes to /api/v1 with credentials same-origin and no CSRF fetch', async () => {
    const fetchMock = scriptedFetch(() => jsonResponse({ items: [], page: 0, size: 20, total: 0 }));
    const client = await loadClient();

    await client.request('GET', '/projects');

    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(url).toBe('/api/v1/projects');
    expect(init.credentials).toBe('same-origin');
    expect(init.method).toBe('GET');
    expect(sentHeaders(init)['X-CSRF-TOKEN']).toBeUndefined();
  });

  it('a write first reads /auth/csrf and attaches the returned header', async () => {
    const fetchMock = scriptedFetch((url) =>
      url === '/api/v1/auth/csrf'
        ? jsonResponse({ token: 'tok-1', headerName: 'X-CSRF-TOKEN' })
        : jsonResponse({ jobId: '1', status: 'QUEUED' }, 201),
    );
    const client = await loadClient();

    await client.request('POST', '/projects/1/deployments', { body: { a: 1 } });

    expect(fetchMock).toHaveBeenCalledTimes(2);
    const [csrfUrl] = fetchMock.mock.calls[0] as [string];
    const [writeUrl, writeInit] = fetchMock.mock.calls[1] as [string, RequestInit];
    expect(csrfUrl).toBe('/api/v1/auth/csrf');
    expect(writeUrl).toBe('/api/v1/projects/1/deployments');
    expect(sentHeaders(writeInit)['X-CSRF-TOKEN']).toBe('tok-1');
    expect(sentHeaders(writeInit)['Content-Type']).toBe('application/json');
    expect(writeInit.body).toBe(JSON.stringify({ a: 1 }));
  });

  it('caches the CSRF token across consecutive writes', async () => {
    const fetchMock = scriptedFetch((url) =>
      url === '/api/v1/auth/csrf'
        ? jsonResponse({ token: 'tok-1', headerName: 'X-CSRF-TOKEN' })
        : jsonResponse({ jobId: '1', status: 'QUEUED' }, 201),
    );
    const client = await loadClient();

    await client.request('POST', '/projects/1/runs', { body: {} });
    await client.request('POST', '/projects/1/commands', { body: {} });

    const csrfCalls = fetchMock.mock.calls.filter(
      (call) => (call[0] as string) === '/api/v1/auth/csrf',
    );
    expect(csrfCalls).toHaveLength(1);
    expect(fetchMock).toHaveBeenCalledTimes(3);
  });

  it('propagates If-Match and Idempotency-Key as explicit preconditions', async () => {
    const fetchMock = scriptedFetch((url) =>
      url === '/api/v1/auth/csrf'
        ? jsonResponse({ token: 'tok-1', headerName: 'X-CSRF-TOKEN' })
        : jsonResponse({ jobId: '5', status: 'QUEUED' }, 201),
    );
    const client = await loadClient();

    await client.request('POST', '/targets/9/rollbacks', {
      body: { releaseId: '123' },
      ifMatch: '"4"',
      idempotencyKey: 'idem-1',
    });

    const [, init] = fetchMock.mock.calls[1] as [string, RequestInit];
    expect(sentHeaders(init)['If-Match']).toBe('"4"');
    expect(sentHeaders(init)['Idempotency-Key']).toBe('idem-1');
  });
});

describe('error mapping', () => {
  it('maps a ProblemDetail body to ApiError with code, status and traceId', async () => {
    scriptedFetch((url) =>
      url === '/api/v1/auth/csrf'
        ? jsonResponse({ token: 'tok-1', headerName: 'X-CSRF-TOKEN' })
        : jsonResponse(
            { title: 'Conflict', status: 409, code: 'VERSION_CONFLICT', detail: '版本冲突', traceId: 't-9' },
            409,
          ),
    );
    const client = await loadClient();

    const error = await client
      .request('POST', '/projects/1/deployments', { body: {} })
      .catch((e: unknown) => e);

    expect(client.isApiError(error)).toBe(true);
    expect(error).toMatchObject({
      kind: 'http',
      status: 409,
      code: 'VERSION_CONFLICT',
      detail: '版本冲突',
      traceId: 't-9',
    });
  });

  it('retries a write exactly once when the CSRF token was rotated (403 INVALID_CSRF)', async () => {
    let csrfIssue = 0;
    let writeAttempt = 0;
    const fetchMock = scriptedFetch((url, init) => {
      if (url === '/api/v1/auth/csrf') {
        csrfIssue += 1;
        return jsonResponse({ token: `tok-${csrfIssue}`, headerName: 'X-CSRF-TOKEN' });
      }
      writeAttempt += 1;
      if (writeAttempt === 1) {
        return jsonResponse({ status: 403, code: 'INVALID_CSRF', detail: 'csrf' }, 403);
      }
      const token = sentHeaders(init)['X-CSRF-TOKEN'];
      return jsonResponse({ jobId: '1', status: 'QUEUED', acceptedWith: token }, 201);
    });
    const client = await loadClient();

    const result = await client.request<{ acceptedWith: string }>('POST', '/projects/1/runs', {
      body: {},
    });

    expect(result.acceptedWith).toBe('tok-2');
    expect(fetchMock).toHaveBeenCalledTimes(4); // csrf#1, write#1, csrf#2, write#2
  });

  it('maps a transport failure to a network ApiError without touching the session', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => {
        throw new TypeError('fetch failed');
      }),
    );
    const client = await loadClient();
    const handler = vi.fn();
    client.setUnauthorizedHandler(handler);

    const error = await client.request('GET', '/projects').catch((e: unknown) => e);

    expect(client.isApiError(error)).toBe(true);
    expect(error).toMatchObject({ kind: 'network', status: 0, code: 'NETWORK_ERROR' });
    expect(handler).not.toHaveBeenCalled();
  });

  it('rejects an unparseable success body as a parse error', async () => {
    scriptedFetch(() => new Response('not-json', { status: 200 }));
    const client = await loadClient();

    const error = await client.request('GET', '/projects').catch((e: unknown) => e);

    expect(client.isApiError(error)).toBe(true);
    expect(error).toMatchObject({ kind: 'parse', code: 'INVALID_RESPONSE' });
  });

  it('treats 204 / empty body as an empty success', async () => {
    scriptedFetch((url) =>
      url === '/api/v1/auth/csrf'
        ? jsonResponse({ token: 'tok-1', headerName: 'X-CSRF-TOKEN' })
        : new Response(null, { status: 204 }),
    );
    const client = await loadClient();

    await expect(client.request('POST', '/projects/1/archive', { body: {} })).resolves.toBeUndefined();
  });
});

describe('401 session-expiry hook', () => {
  it('fires for a 401 outside /auth/**', async () => {
    scriptedFetch(() => jsonResponse({ status: 401, code: 'UNAUTHENTICATED' }, 401));
    const client = await loadClient();
    const handler = vi.fn();
    client.setUnauthorizedHandler(handler);

    await client.request('GET', '/projects').catch(() => undefined);

    expect(handler).toHaveBeenCalledTimes(1);
  });

  it('does not fire for a 401 on /auth/** (anonymous probing is normal)', async () => {
    scriptedFetch(() => jsonResponse({ status: 401, code: 'UNAUTHENTICATED' }, 401));
    const client = await loadClient();
    const handler = vi.fn();
    client.setUnauthorizedHandler(handler);

    await client.request('GET', '/auth/me').catch(() => undefined);

    expect(handler).not.toHaveBeenCalled();
  });
});

describe('query serialization and helpers', () => {
  it('skips undefined / null / empty query values but keeps zero', async () => {
    const fetchMock = scriptedFetch(() => jsonResponse({}));
    const client = await loadClient();

    await client.request('GET', '/jobs/1/logs', { query: { page: 0, cursor: undefined, q: '' } });

    const [url] = fetchMock.mock.calls[0] as [string];
    expect(url).toBe('/api/v1/jobs/1/logs?page=0');
  });

  it('serializes provided query values in insertion order', async () => {
    const fetchMock = scriptedFetch(() => jsonResponse({}));
    const client = await loadClient();

    await client.request('GET', '/jobs/1/logs', { query: { cursor: 'abc', size: 50 } });

    const [url] = fetchMock.mock.calls[0] as [string];
    expect(url).toBe('/api/v1/jobs/1/logs?cursor=abc&size=50');
  });

  it('formats If-Match values exactly like the server EntityTags.format', async () => {
    const client = await loadClient();
    expect(client.entityTag(3)).toBe('"3"');
    expect(client.entityTag(0)).toBe('"0"');
  });

  it('generates distinct non-empty idempotency keys', async () => {
    const client = await loadClient();
    const a = client.newIdempotencyKey();
    const b = client.newIdempotencyKey();
    expect(a).toBeTruthy();
    expect(b).toBeTruthy();
    expect(a).not.toBe(b);
  });

  it('describeError never invents success and names the real failure', async () => {
    const client = await loadClient();
    const http = (status: number, code: string, extra: Record<string, unknown> = {}) =>
      new client.ApiError({ kind: 'http', status, code, title: 'T', detail: '', ...extra });

    expect(client.describeError(http(401, 'INVALID_CREDENTIALS'))).toBe('用户名或密码错误。');
    expect(client.describeError(http(401, 'UNAUTHENTICATED'))).toBe('会话已过期或未登录，请重新登录。');
    expect(client.describeError(http(403, 'INVALID_CSRF'))).toBe('安全令牌已失效（CSRF），请重试。');
    expect(client.describeError(http(403, 'FORBIDDEN'))).toContain('权限不足');
    expect(client.describeError(http(429, 'RATE_LIMITED'))).toBe('尝试过于频繁，请稍后再试。');
    expect(
      client.describeError(new client.ApiError({ kind: 'network', status: 0, code: 'NETWORK_ERROR', title: '', detail: '' })),
    ).toContain('/api/v1');
    const withTrace = new client.ApiError({
      kind: 'http',
      status: 500,
      code: 'INTERNAL',
      title: 'boom',
      detail: '服务器错误',
      traceId: 't-1',
    });
    expect(client.describeError(withTrace)).toBe('服务器错误（traceId: t-1）');
  });
});

describe('raw bytes upload (portal icon)', () => {
  it('sends the exact blob with the declared media type, a CSRF token and If-Match - never a JSON envelope', async () => {
    const fetchMock = scriptedFetch((url) =>
      url === '/api/v1/auth/csrf'
        ? jsonResponse({ token: 'tok-1', headerName: 'X-CSRF-TOKEN' })
        : jsonResponse({ id: '9', version: 1 }, 200, { ETag: '"1"' }),
    );
    const client = await loadClient();
    const bytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);

    const response = await client.requestWithResponse('PUT', '/portal/custom-apps/9/icon', {
      rawBody: { data: new Blob([bytes], { type: 'image/png' }), contentType: 'image/png' },
      ifMatch: '"0"',
    });

    expect(fetchMock).toHaveBeenCalledTimes(2);
    const [url, init] = fetchMock.mock.calls[1] as [string, RequestInit];
    expect(url).toBe('/api/v1/portal/custom-apps/9/icon');
    expect(init.method).toBe('PUT');
    expect(sentHeaders(init)['Content-Type']).toBe('image/png');
    expect(sentHeaders(init)['X-CSRF-TOKEN']).toBe('tok-1');
    expect(sentHeaders(init)['If-Match']).toBe('"0"');
    // The body stays raw image bytes: same size, same media type, not a string.
    const sent = init.body as Blob;
    expect(sent).toBeInstanceOf(Blob);
    expect(sent.size).toBe(bytes.length);
    expect(sent.type).toBe('image/png');
    expect(typeof init.body).not.toBe('string');
    // The response still resolves the ETag header for the follow-up precondition.
    expect(response.etag).toBe('"1"');
    expect(response.body).toEqual({ id: '9', version: 1 });
  });
});
