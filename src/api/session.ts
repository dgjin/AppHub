/**
 * Session store for the /api/v1 backend.
 *
 * Contract rules encoded here: GET /auth/me answers 401 while anonymous, login
 * posts URL-encoded credentials, the CSRF token is re-read after login/logout
 * (the server rotates the session), and a 401 anywhere else means the session
 * ended and the user must be asked to sign in again.
 */

import { apiRequest } from './endpoints';
import { ApiError, describeError, invalidateCsrf, isApiError, setUnauthorizedHandler } from './client';
import type { UserSummary } from './types';

export type SessionStatus = 'loading' | 'anonymous' | 'authenticated' | 'expired' | 'unavailable';

export interface SessionState {
  status: SessionStatus;
  user: UserSummary | null;
  /** Real reason shown next to the sign-in form; never a fabricated hint. */
  message: string | null;
}

const listeners = new Set<() => void>();
let state: SessionState = { status: 'loading', user: null, message: null };

function setState(next: SessionState): void {
  state = next;
  for (const listener of listeners) {
    listener();
  }
}

export function getSessionSnapshot(): SessionState {
  return state;
}

export function subscribeSession(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

/** Flip into the expired state; anonymous visitors stay anonymous. */
export function markSessionExpired(): void {
  if (state.status === 'loading' || state.status === 'authenticated') {
    setState({
      status: 'expired',
      user: null,
      message: '会话已过期或已被撤销，请重新登录。',
    });
  }
}

export async function loadSession(): Promise<SessionState> {
  try {
    const user = await apiRequest<UserSummary>('GET', '/auth/me');
    setState({ status: 'authenticated', user, message: null });
  } catch (error) {
    if (isApiError(error) && error.status === 401) {
      setState({ status: 'anonymous', user: null, message: null });
    } else {
      setState({
        status: 'unavailable',
        user: null,
        message: describeError(error),
      });
    }
  }
  return state;
}

export async function login(username: string, password: string): Promise<UserSummary> {
  const user = await apiRequest<UserSummary>('POST', '/auth/login', {
    form: { username, password },
  });
  // The session (and with it the CSRF token) was rotated; drop the old token and
  // obtain the new one before any further write.
  invalidateCsrf();
  if (!user || !user.id) {
    const reloaded = await loadSession();
    if (!reloaded.user) {
      throw new ApiError({
        kind: 'http',
        status: 500,
        code: 'INVALID_RESPONSE',
        title: 'Login response',
        detail: '登录响应缺少用户信息，请重试。',
      });
    }
    return reloaded.user;
  }
  setState({ status: 'authenticated', user, message: null });
  return user;
}

export async function logout(): Promise<void> {
  try {
    await apiRequest<void>('POST', '/auth/logout');
  } catch (error) {
    // A logout that 401s means the session is already gone; anything else is
    // still surfaced to the caller so the UI can react.
    if (!(isApiError(error) && error.status === 401)) {
      invalidateCsrf();
      setState({ status: 'anonymous', user: null, message: null });
      throw error;
    }
  }
  invalidateCsrf();
  setState({ status: 'anonymous', user: null, message: null });
}

let initialized = false;

/** Wire the 401 hook and load the current session exactly once. */
export function initSession(): void {
  if (initialized) {
    return;
  }
  initialized = true;
  setUnauthorizedHandler(markSessionExpired);
  void loadSession();
}
