/**
 * Same-origin HTTP layer for the /api/v1 backend.
 *
 * Every write goes through here so a few contract rules cannot be forgotten:
 * session cookie (credentials: same-origin), CSRF token obtained from
 * GET /auth/csrf and re-read after login, ProblemDetail mapped to ApiError,
 * and If-Match / Idempotency-Key propagated as explicit preconditions.
 *
 * The browser never talks to the legacy Express API; the path is fixed to
 * /api/v1 and `vite.config.ts` proxies that prefix to the local backend.
 */

import type { CsrfToken, ProblemDetail } from './types';

export const API_BASE = '/api/v1';

export type HttpMethod = 'GET' | 'POST' | 'PUT' | 'DELETE';

export type ApiErrorKind = 'http' | 'network' | 'parse';

export class ApiError extends Error {
  readonly kind: ApiErrorKind;
  readonly status: number;
  readonly code: string;
  readonly title: string;
  readonly detail: string;
  readonly traceId: string | null;
  readonly problem: ProblemDetail | null;

  constructor(init: {
    kind: ApiErrorKind;
    status: number;
    code: string;
    title: string;
    detail: string;
    traceId?: string | null;
    problem?: ProblemDetail | null;
  }) {
    super(init.detail || init.title || 'Request failed');
    this.name = 'ApiError';
    this.kind = init.kind;
    this.status = init.status;
    this.code = init.code;
    this.title = init.title;
    this.detail = init.detail;
    this.traceId = init.traceId ?? null;
    this.problem = init.problem ?? null;
  }
}

export function isApiError(value: unknown): value is ApiError {
  return value instanceof ApiError;
}

/** Human-readable feedback for toasts and inline states; never invents success. */
export function describeError(error: unknown): string {
  if (isApiError(error)) {
    if (error.kind === 'network') {
      return '无法连接后端服务（/api/v1 代理不可达），请确认本地 API 已启动。';
    }
    if (error.status === 401 && error.code === 'INVALID_CREDENTIALS') {
      return '用户名或密码错误。';
    }
    if (error.status === 401) {
      return '会话已过期或未登录，请重新登录。';
    }
    if (error.status === 403 && error.code === 'INVALID_CSRF') {
      return '安全令牌已失效（CSRF），请重试。';
    }
    if (error.status === 403) {
      return `权限不足${error.detail ? `：${error.detail}` : '。'}`;
    }
    if (error.status === 429) {
      return '尝试过于频繁，请稍后再试。';
    }
    const suffix = error.traceId ? `（traceId: ${error.traceId}）` : '';
    return `${error.detail || error.title || '请求失败'}${suffix}`;
  }
  if (error instanceof Error) {
    return error.message;
  }
  return String(error);
}

export function newIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID();
  }
  return `idem-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

/**
 * If-Match value for an aggregate version; mirrors EntityTags.format on the
 * server ("<version>" quoted). ETags read from a header are already formatted.
 */
export function entityTag(version: number): string {
  return `"${version}"`;
}

/**
 * Raw request bytes (portal icon upload). The caller owns the exact media
 * type; the server still magic-checks the content against it.
 */
export interface RawBody {
  data: ArrayBuffer | Blob;
  contentType: string;
}

export interface RequestOptions {
  query?: Record<string, unknown>;
  body?: unknown;
  rawBody?: RawBody;
  form?: Record<string, string>;
  headers?: Record<string, string>;
  ifMatch?: string;
  idempotencyKey?: string;
  signal?: AbortSignal;
}

export interface ApiResponse<T> {
  status: number;
  etag: string | null;
  body: T;
}

let csrfToken: CsrfToken | null = null;
let csrfInFlight: Promise<CsrfToken> | null = null;

type UnauthorizedHandler = () => void;
let unauthorizedHandler: UnauthorizedHandler | null = null;

/** The session store subscribes here to flip into the expired state on a real 401. */
export function setUnauthorizedHandler(handler: UnauthorizedHandler | null): void {
  unauthorizedHandler = handler;
}

/**
 * Drop the cached token. Called after login/logout because the server rotates
 * the session (and therefore the token) at both transitions.
 */
export function invalidateCsrf(): void {
  csrfToken = null;
  csrfInFlight = null;
}

export async function csrf(): Promise<CsrfToken> {
  if (csrfToken) {
    return csrfToken;
  }
  if (!csrfInFlight) {
    csrfInFlight = send('GET', '/auth/csrf', {})
      .then(async (response) => {
        const token = JSON.parse(response.text) as CsrfToken;
        csrfToken = token;
        return token;
      })
      .finally(() => {
        csrfInFlight = null;
      });
  }
  return csrfInFlight;
}

interface RawResponse {
  status: number;
  etag: string | null;
  text: string;
}

function buildPath(path: string, query?: RequestOptions['query']): string {
  const url = path.startsWith('/') ? path : `/${path}`;
  if (!query) {
    return API_BASE + url;
  }
  const params = new URLSearchParams();
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined || value === null || value === '') {
      continue;
    }
    params.set(key, String(value));
  }
  const serialized = params.toString();
  return API_BASE + url + (serialized ? `?${serialized}` : '');
}

async function send(method: HttpMethod, path: string, options: RequestOptions): Promise<RawResponse> {
  const headers: Record<string, string> = { Accept: 'application/json', ...options.headers };

  const isWrite = method !== 'GET';
  if (isWrite && !path.startsWith('/auth/csrf')) {
    const token = await csrf();
    headers[token.headerName] = token.token;
  }

  let body: BodyInit | undefined;
  if (options.rawBody) {
    headers['Content-Type'] = options.rawBody.contentType;
    body = options.rawBody.data;
  } else if (options.form) {
    headers['Content-Type'] = 'application/x-www-form-urlencoded';
    body = new URLSearchParams(options.form).toString();
  } else if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    body = JSON.stringify(options.body);
  }
  if (options.ifMatch) {
    headers['If-Match'] = options.ifMatch;
  }
  if (options.idempotencyKey) {
    headers['Idempotency-Key'] = options.idempotencyKey;
  }

  let response: Response;
  try {
    response = await fetch(buildPath(path, options.query), {
      method,
      headers,
      body,
      credentials: 'same-origin',
      signal: options.signal,
    });
  } catch (transportError) {
    throw new ApiError({
      kind: 'network',
      status: 0,
      code: 'NETWORK_ERROR',
      title: 'Network error',
      detail: transportError instanceof Error ? transportError.message : 'Network request failed',
    });
  }

  const text = await response.text();
  if (!response.ok) {
    throw problemToError(response, text);
  }
  return { status: response.status, etag: response.headers.get('ETag'), text };
}

function problemToError(response: Response, text: string): ApiError {
  let problem: ProblemDetail | null = null;
  if (text) {
    try {
      problem = JSON.parse(text) as ProblemDetail;
    } catch {
      problem = null;
    }
  }
  const code = problem?.code || (response.status === 403 ? 'FORBIDDEN' : `HTTP_${response.status}`);
  return new ApiError({
    kind: 'http',
    status: response.status,
    code,
    title: problem?.title || response.statusText || 'Request failed',
    detail: problem?.detail || `请求失败（HTTP ${response.status}）`,
    traceId: problem?.traceId ?? null,
    problem,
  });
}

async function sendWithCsrfRetry(method: HttpMethod, path: string, options: RequestOptions): Promise<RawResponse> {
  try {
    return await send(method, path, options);
  } catch (error) {
    // A rotated or expired token is always refused before any side effect, so one
    // retry with a fresh token is safe; anything else bubbles up unchanged.
    if (isApiError(error) && error.status === 403 && error.code === 'INVALID_CSRF') {
      invalidateCsrf();
      return await send(method, path, options);
    }
    throw error;
  }
}

function notifyUnauthorized(path: string, error: ApiError): void {
  // 401 on /auth/** is a normal answer (anonymous /me, bad credentials); a 401
  // anywhere else means the server-side session is gone and the UI must react.
  if (error.status !== 401 || path.startsWith('/auth/')) {
    return;
  }
  if (unauthorizedHandler) {
    unauthorizedHandler();
  }
}

export async function request<T>(method: HttpMethod, path: string, options: RequestOptions = {}): Promise<T> {
  return (await requestWithResponse<T>(method, path, options)).body;
}

export async function requestWithResponse<T>(
  method: HttpMethod,
  path: string,
  options: RequestOptions = {},
): Promise<ApiResponse<T>> {
  let raw: RawResponse;
  try {
    raw = await sendWithCsrfRetry(method, path, options);
  } catch (error) {
    if (isApiError(error)) {
      notifyUnauthorized(path, error);
    }
    throw error;
  }
  if (raw.status === 204 || raw.text === '') {
    return { status: raw.status, etag: raw.etag, body: undefined as T };
  }
  try {
    return { status: raw.status, etag: raw.etag, body: JSON.parse(raw.text) as T };
  } catch {
    throw new ApiError({
      kind: 'parse',
      status: raw.status,
      code: 'INVALID_RESPONSE',
      title: 'Invalid response',
      detail: '服务端返回了无法解析的响应体。',
    });
  }
}
