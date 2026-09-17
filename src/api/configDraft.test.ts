/**
 * Draft-model tests (src/api/configDraft.ts) for the P5-03 gate:
 *
 * - editing ordinary fields must never write a mask back, and secret entries
 *   must stay exact version references with keep/replace/delete semantics;
 * - only changed entries become part of the request (omitted keys are keep);
 * - reloading rebuilds the draft from server state (no half-applied form).
 */

import { describe, expect, it } from 'vitest';
import {
  SECRET_MASK,
  buildConfigChangeRequest,
  buildDraft,
  displayValue,
  draftIsDirty,
  isMaskOrPlaceholder,
  parseFieldText,
  type ConfigDraft,
} from './configDraft';
import type { ConfigVersionView } from './types';

const VERSION: ConfigVersionView = {
  id: '31',
  projectId: '42',
  configId: '7',
  relativePath: '.env',
  versionNo: 3,
  fields: { APP_PORT: 8080, DEBUG: false, HOST: '127.0.0.1' },
  secrets: {
    DB_PASSWORD: { state: 'SET', secretVersionId: '11' },
    API_TOKEN: { state: 'SET', secretVersionId: '12' },
  },
  contentDigest: 'sha256:abc',
  createdAt: '2026-09-14T00:00:00Z',
};

function draftOf(): ConfigDraft {
  return buildDraft(VERSION, '.env', 3);
}

function editField(draft: ConfigDraft, name: string, patch: Partial<ConfigDraft['fields'][number]>): ConfigDraft {
  return { ...draft, fields: draft.fields.map(field => (field.name === name ? { ...field, ...patch } : field)) };
}

function editSecret(draft: ConfigDraft, name: string, patch: Partial<ConfigDraft['secrets'][number]>): ConfigDraft {
  return { ...draft, secrets: draft.secrets.map(secret => (secret.name === name ? { ...secret, ...patch } : secret)) };
}

describe('mask policy', () => {
  it('recognises all-stars and the server placeholder words', () => {
    expect(isMaskOrPlaceholder('****')).toBe(true);
    expect(isMaskOrPlaceholder('  ****  ')).toBe(true);
    expect(isMaskOrPlaceholder('changeme')).toBe(true);
    expect(isMaskOrPlaceholder('Placeholder')).toBe(true);
    expect(isMaskOrPlaceholder('redacted')).toBe(true);
    expect(isMaskOrPlaceholder('replace_me')).toBe(true);
  });

  it('does not classify real values as masks', () => {
    expect(isMaskOrPlaceholder('')).toBe(false);
    expect(isMaskOrPlaceholder('s3cr*t')).toBe(false);
    expect(isMaskOrPlaceholder('127.0.0.1')).toBe(false);
  });

  it('the display mask constant is bullets, not stars', () => {
    expect(SECRET_MASK).toBe('••••••');
    expect(SECRET_MASK).not.toContain('*');
  });
});

describe('buildDraft', () => {
  it('lists fields and secrets sorted, with keep defaults and no dirt', () => {
    const draft = draftOf();
    expect(draft.fields.map(field => field.name)).toEqual(['APP_PORT', 'DEBUG', 'HOST']);
    expect(draft.secrets.map(secret => secret.name)).toEqual(['API_TOKEN', 'DB_PASSWORD']);
    expect(draft.secrets.every(secret => secret.op === 'keep')).toBe(true);
    expect(draftIsDirty(draft)).toBe(false);
  });

  it('a pristine draft has nothing to submit and says so', () => {
    const built = buildConfigChangeRequest(draftOf());
    expect(built.input).toBeNull();
    expect(built.errors).toEqual(['没有任何修改可保存；无变化的提交会被服务端以 409 拒绝。']);
  });

  it('a null version is a valid first-creation draft with baseVersion 0', () => {
    const draft = buildDraft(null, '.env', 0);
    expect(draft.fields).toEqual([]);
    expect(draft.secrets).toEqual([]);
    expect(draftIsDirty(draft)).toBe(false);
  });
});

describe('ordinary fields', () => {
  it('sends only the changed field and keeps its numeric type', () => {
    const draft = editField(draftOf(), 'APP_PORT', { text: '9090' });
    const built = buildConfigChangeRequest(draft);
    expect(built.errors).toEqual([]);
    expect(built.input).toEqual({
      relativePath: '.env',
      baseVersion: 3,
      fields: { APP_PORT: { op: 'set', value: 9090 } },
      secrets: {},
    });
  });

  it('keeps booleans boolean when the text still parses', () => {
    const draft = editField(draftOf(), 'DEBUG', { text: 'true' });
    expect(buildConfigChangeRequest(draft).input?.fields).toEqual({ DEBUG: { op: 'set', value: true } });
    expect(parseFieldText('true', false)).toBe(true);
    expect(parseFieldText('yes', false)).toBe('yes');
  });

  it('refuses a star mask as an ordinary value before any request exists', () => {
    const draft = editField(draftOf(), 'HOST', { text: '****' });
    const built = buildConfigChangeRequest(draft);
    expect(built.input).toBeNull();
    expect(built.errors.join(' ')).toContain('掩码或占位符不能作为普通值提交：HOST');
  });

  it('refuses a placeholder word as an ordinary value', () => {
    const draft = editField(draftOf(), 'HOST', { text: 'changeme' });
    const built = buildConfigChangeRequest(draft);
    expect(built.input).toBeNull();
    expect(built.errors.join(' ')).toContain('HOST');
  });

  it('deletes an existing field only via an explicit delete', () => {
    const draft = editField(draftOf(), 'HOST', { removed: true });
    expect(buildConfigChangeRequest(draft).input?.fields).toEqual({ HOST: { op: 'delete' } });
  });

  it('adds a new field and refuses a nameless or duplicating one', () => {
    const added = {
      ...draftOf(),
      fields: [...draftOf().fields, { name: 'FEATURE_FLAG', original: null, text: 'on', removed: false }],
    };
    expect(buildConfigChangeRequest(added).input?.fields).toEqual({ FEATURE_FLAG: { op: 'set', value: 'on' } });

    const empty = {
      ...draftOf(),
      fields: [...draftOf().fields, { name: 'EMPTY_ONE', original: null, text: '', removed: false }],
    };
    expect(buildConfigChangeRequest(empty).input).toBeNull();

    const duplicate = {
      ...draftOf(),
      fields: [...draftOf().fields, { name: 'HOST', original: null, text: 'x', removed: false }],
    };
    const built = buildConfigChangeRequest(duplicate);
    expect(built.input).toBeNull();
    expect(built.errors.join(' ')).toContain('字段名重复：HOST');
  });

  it('refuses a name that is both an ordinary field and a secret reference', () => {
    const collision = {
      ...draftOf(),
      fields: [...draftOf().fields, { name: 'DB_PASSWORD', original: null, text: 'x', removed: false }],
    };
    const built = buildConfigChangeRequest(collision);
    expect(built.input).toBeNull();
    expect(built.errors.join(' ')).toContain('同一名称不能既是普通字段又是秘密引用：DB_PASSWORD');
  });

  it('refuses an invalid field name', () => {
    const invalid = {
      ...draftOf(),
      fields: [...draftOf().fields, { name: '1BAD NAME', original: null, text: 'x', removed: false }],
    };
    expect(buildConfigChangeRequest(invalid).input).toBeNull();
  });
});

describe('secret references', () => {
  it('keep is omitted from the request entirely', () => {
    const draft = editField(draftOf(), 'HOST', { text: '0.0.0.0' });
    const built = buildConfigChangeRequest(draft);
    expect(built.input?.secrets).toEqual({});
  });

  it('replace carries the exact target version id and never a value', () => {
    const draft = editSecret(draftOf(), 'DB_PASSWORD', { op: 'replace', replaceVersionId: '99' });
    const built = buildConfigChangeRequest(draft);
    expect(built.input?.secrets).toEqual({ DB_PASSWORD: { op: 'set', secretVersionId: '99' } });
    expect(JSON.stringify(built.input)).not.toContain(SECRET_MASK);
  });

  it('replace without a target is refused', () => {
    const draft = editSecret(draftOf(), 'API_TOKEN', { op: 'replace', replaceVersionId: '' });
    const built = buildConfigChangeRequest(draft);
    expect(built.input).toBeNull();
    expect(built.errors.join(' ')).toContain('API_TOKEN');
  });

  it('replace pointing back at the pinned version is a no-op, not a 409 request', () => {
    const draft = editSecret(draftOf(), 'API_TOKEN', { op: 'replace', replaceVersionId: '12' });
    expect(draftIsDirty(draft)).toBe(false);
    const built = buildConfigChangeRequest(draft);
    expect(built.input).toBeNull();
    expect(built.errors.join(' ')).toContain('没有任何修改可保存');
  });

  it('delete is an explicit delete operation', () => {
    const draft = editSecret(draftOf(), 'API_TOKEN', { op: 'delete' });
    expect(buildConfigChangeRequest(draft).input?.secrets).toEqual({ API_TOKEN: { op: 'delete' } });
  });

  it('a new reference (created by pointing at the current head) submits op:set', () => {
    const draft: ConfigDraft = {
      ...draftOf(),
      secrets: [...draftOf().secrets, { name: 'NEW_SECRET', originalVersionId: '', op: 'replace', replaceVersionId: '77' }],
    };
    expect(buildConfigChangeRequest(draft).input?.secrets).toEqual({ NEW_SECRET: { op: 'set', secretVersionId: '77' } });
  });

  it('the whole request can never contain the display mask', () => {
    const draft = editSecret(draftOf(), 'DB_PASSWORD', { op: 'replace', replaceVersionId: '99' });
    const built = buildConfigChangeRequest(draft);
    const serialized = JSON.stringify(built.input);
    expect(serialized).not.toContain('•');
    expect(serialized).not.toContain('****');
  });
});

describe('display helpers', () => {
  it('displayValue stringifies scalars without changing them', () => {
    expect(displayValue('127.0.0.1')).toBe('127.0.0.1');
    expect(displayValue(8080)).toBe('8080');
    expect(displayValue(false)).toBe('false');
  });
});
