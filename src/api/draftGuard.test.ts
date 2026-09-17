/**
 * Draft/response guard semantics (src/api/draftGuard.ts).
 *
 * P5-04's promise rests on three pure decisions:
 * - LatestGuard: only the newest claim may apply a response, so an older
 *   request can never overwrite newer state (15s poll vs manual refresh vs
 *   reload-after-save vs project/tab switches);
 * - reconcileDraft: a dirty draft is never silently replaced, and a server
 *   move underneath it becomes a visible conflict instead of a coin flip;
 * - isWriteConflict: concurrent-edit refusals are exactly 409/412.
 */

import { describe, expect, it } from 'vitest';
import { ApiError } from './client';
import { createLatestGuard, isWriteConflict, reconcileDraft } from './draftGuard';

function apiError(status: number): ApiError {
  return new ApiError({
    kind: 'http',
    status,
    code: `HTTP_${status}`,
    title: 'refused',
    detail: 'refused',
  });
}

describe('createLatestGuard', () => {
  it('exposes only the newest claim as current', () => {
    const guard = createLatestGuard();
    const first = guard.next();
    const second = guard.next();
    expect(guard.isCurrent(second)).toBe(true);
    expect(guard.isCurrent(first)).toBe(false);
  });

  it('an outstanding claim goes stale the moment a newer one is claimed', async () => {
    const guard = createLatestGuard();
    const slow = guard.next();
    await Promise.resolve();
    // e.g. the 15s poll fires (or the user refreshes) while the first read is
    // still in flight: the first response must be dropped when it lands.
    const fast = guard.next();
    expect(guard.isCurrent(slow)).toBe(false);
    expect(guard.isCurrent(fast)).toBe(true);
  });
});

describe('reconcileDraft', () => {
  const same = (a: string, b: string) => a === b;

  it('a clean editor adopts the server value', () => {
    expect(
      reconcileDraft({ draft: '', server: 'a, b', previousServer: 'a', dirty: false, same }),
    ).toEqual({ value: 'a, b', conflict: false });
  });

  it('a dirty draft survives an unchanged server value', () => {
    expect(
      reconcileDraft({ draft: 'local, edit', server: 'a, b', previousServer: 'a, b', dirty: true, same }),
    ).toEqual({ value: 'local, edit', conflict: false });
  });

  it('a dirty draft is kept and flagged when the server moved underneath it', () => {
    expect(
      reconcileDraft({ draft: 'local, edit', server: 'a, c', previousServer: 'a, b', dirty: true, same }),
    ).toEqual({ value: 'local, edit', conflict: true });
  });

  it('the first observation (no previous server) never fabricates a conflict', () => {
    expect(
      reconcileDraft({ draft: 'local', server: 'a', previousServer: null, dirty: true, same }),
    ).toEqual({ value: 'local', conflict: false });
  });
});

describe('isWriteConflict', () => {
  it('treats exactly 409 and 412 as concurrent-edit refusals', () => {
    expect(isWriteConflict(apiError(412))).toBe(true);
    expect(isWriteConflict(apiError(409))).toBe(true);
  });

  it('leaves validation, auth, server and non-API failures alone', () => {
    expect(isWriteConflict(apiError(400))).toBe(false);
    expect(isWriteConflict(apiError(403))).toBe(false);
    expect(isWriteConflict(apiError(500))).toBe(false);
    expect(isWriteConflict(new Error('boom'))).toBe(false);
    expect(isWriteConflict(null)).toBe(false);
    expect(isWriteConflict(undefined)).toBe(false);
    expect(isWriteConflict({ status: 412 })).toBe(false);
  });
});
