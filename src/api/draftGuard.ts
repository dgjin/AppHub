/**
 * Draft/response guards shared by the polling UI.
 *
 * Two independent problems, one small module:
 *
 * - Out-of-order responses: every loader that can overlap (the 15s project
 *   poll, manual refreshes, tab or project switches, target reloads) claims a
 *   token from a LatestGuard before awaiting and only applies its result while
 *   that token is still the newest one. A stale response is dropped, never
 *   rendered, so an older request can never overwrite newer state.
 * - Dirty drafts: server truth must not overwrite what the user is editing.
 *   reconcileDraft() encodes the whole decision: a clean editor adopts the
 *   server value silently, a dirty editor keeps its draft, and when the server
 *   value moved underneath a dirty draft the caller surfaces a conflict
 *   instead of silently choosing one side.
 *
 * Both functions are pure; components take their guards from useRef.
 */

import { isApiError } from './client';

export interface LatestGuard {
  /** Claim the newest generation token; older claims become stale. */
  next(): number;
  /** Whether the token is still the newest generation. */
  isCurrent(token: number): boolean;
}

export function createLatestGuard(): LatestGuard {
  let generation = 0;
  return {
    next: () => (generation += 1),
    isCurrent: (token: number) => token === generation,
  };
}

export interface DraftSync<T> {
  /** The value the editor should show after the server update. */
  value: T;
  /** True when the server moved while a dirty draft existed (draft kept). */
  conflict: boolean;
}

/**
 * Decide what an editor shows after server truth changed.
 *
 * - clean editor: adopt the server value;
 * - dirty draft, server unmoved: keep the draft untouched;
 * - dirty draft, server moved: keep the draft and report the conflict, so the
 *   caller can ask the user instead of discarding their work.
 */
export function reconcileDraft<T>(input: {
  draft: T;
  server: T;
  previousServer: T | null;
  dirty: boolean;
  same: (a: T, b: T) => boolean;
}): DraftSync<T> {
  if (!input.dirty) {
    return { value: input.server, conflict: false };
  }
  if (input.previousServer === null || input.same(input.previousServer, input.server)) {
    return { value: input.draft, conflict: false };
  }
  return { value: input.draft, conflict: true };
}

/**
 * A concurrent-edit refusal as defined by the contract: a stale If-Match is a
 * 412 and a stale body version is a 409. Both mean "someone else moved the
 * aggregate", never a validation problem.
 */
export function isWriteConflict(error: unknown): boolean {
  return isApiError(error) && (error.status === 412 || error.status === 409);
}
