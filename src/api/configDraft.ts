/**
 * Draft model for the structured configuration editor (P5-03).
 *
 * The legacy textarea flow displayed secrets as `****` inline; a save then
 * wrote those masks back as ordinary values, which the server refuses with
 * 400. The new flow keeps three obligations pure and testable here:
 *
 * - secrets are structured references shown as bullets; a draft only ever
 *   carries keep / replace(secretVersionId) / delete operations, so a mask
 *   string can never enter a request body;
 * - only entries the user actually changed become part of the request
 *   (omitted keys mean keep on the server);
 * - a reload (after 409, tab or project switch) rebuilds the draft from the
 *   server state, so a rejected save never leaves a half-applied form.
 */

import type {
  ConfigCreateInput,
  ConfigFieldChange,
  ConfigSecretChange,
  ConfigVersionView,
  PlainValue,
} from './types';

/** Cosmetic display only; this string is never placed into a request body. */
export const SECRET_MASK = '••••••';

/** Mirrors ConfigVersionService/SecretService: plain all-stars or a known placeholder. */
const PLACEHOLDERS = ['changeme', 'placeholder', 'redacted', 'replace_me'];

const FIELD_NAME_PATTERN = /^[A-Za-z_][A-Za-z0-9_.-]{0,127}$/;

/** The server's requirePlainValue / requireRealValue rule, applied client-side to fail fast. */
export function isMaskOrPlaceholder(text: string): boolean {
  const trimmed = text.trim().toLowerCase();
  if (trimmed.length === 0) {
    return false;
  }
  return [...trimmed].every(character => character === '*') || PLACEHOLDERS.includes(trimmed);
}

export function displayValue(value: PlainValue): string {
  return String(value);
}

export interface ConfigFieldDraft {
  name: string;
  /** null = a field that does not exist in the loaded version yet. */
  original: PlainValue | null;
  text: string;
  removed: boolean;
}

export type SecretDraftOp = 'keep' | 'replace' | 'delete';

export interface ConfigSecretDraft {
  name: string;
  /** The pinned version in the loaded version; display never shows a value. */
  originalVersionId: string;
  op: SecretDraftOp;
  /** Target version for a replace; irrelevant for keep/delete. */
  replaceVersionId: string;
}

export interface ConfigDraft {
  relativePath: string;
  /** 0 at first creation, else the aggregate version the draft was read with. */
  baseVersion: number;
  fields: ConfigFieldDraft[];
  secrets: ConfigSecretDraft[];
}

export function buildDraft(
  version: ConfigVersionView | null,
  relativePath: string,
  baseVersion: number,
): ConfigDraft {
  const fields: ConfigFieldDraft[] = Object.entries(version?.fields ?? {})
    .sort(([left], [right]) => left.localeCompare(right))
    .map(([name, value]) => ({ name, original: value, text: displayValue(value), removed: false }));
  const secrets: ConfigSecretDraft[] = Object.entries(version?.secrets ?? {})
    .sort(([left], [right]) => left.localeCompare(right))
    .map(([name, reference]) => ({
      name,
      originalVersionId: reference.secretVersionId,
      op: 'keep' as const,
      replaceVersionId: reference.secretVersionId,
    }));
  return { relativePath, baseVersion, fields, secrets };
}

/**
 * Typed text keeps the original scalar type when it still parses as one, so
 * editing `8080` to `9090` does not silently turn a number into a string.
 */
export function parseFieldText(text: string, original: PlainValue | null): PlainValue {
  if (original === null) {
    return text;
  }
  if (typeof original === 'number' && text.trim() !== '' && Number.isFinite(Number(text))) {
    return Number(text);
  }
  if (typeof original === 'boolean' && (text === 'true' || text === 'false')) {
    return text === 'true';
  }
  return text;
}

export function fieldDraftChanged(draft: ConfigFieldDraft): boolean {
  if (draft.removed) {
    return draft.original !== null;
  }
  if (draft.original === null) {
    return draft.text !== '';
  }
  return draft.text !== displayValue(draft.original);
}

export function secretDraftChanged(draft: ConfigSecretDraft): boolean {
  if (draft.op === 'delete') {
    return true;
  }
  if (draft.op === 'replace') {
    return draft.replaceVersionId !== '' && draft.replaceVersionId !== draft.originalVersionId;
  }
  return false;
}

export function draftIsDirty(draft: ConfigDraft): boolean {
  return draft.fields.some(fieldDraftChanged) || draft.secrets.some(secretDraftChanged);
}

export interface ConfigBuildResult {
  /** null whenever the draft cannot be submitted; see errors. */
  input: ConfigCreateInput | null;
  errors: string[];
}

/**
 * Compiles the draft into exactly the request the contract accepts: omitted
 * keys mean keep, fields carry set/delete of non-secret scalars, secrets carry
 * set/delete of exact version ids. Masks and placeholders are refused here the
 * same way the server refuses them.
 */
export function buildConfigChangeRequest(draft: ConfigDraft): ConfigBuildResult {
  const errors: string[] = [];
  const fields: Record<string, ConfigFieldChange> = {};
  const secrets: Record<string, ConfigSecretChange> = {};

  const fieldNames = new Set<string>();
  for (const field of draft.fields) {
    if (fieldNames.has(field.name)) {
      errors.push(`字段名重复：${field.name}`);
      continue;
    }
    fieldNames.add(field.name);
  }
  const secretNames = new Set<string>();
  for (const secret of draft.secrets) {
    if (secretNames.has(secret.name)) {
      errors.push(`秘密名重复：${secret.name}`);
      continue;
    }
    secretNames.add(secret.name);
  }
  for (const name of fieldNames) {
    if (secretNames.has(name)) {
      errors.push(`同一名称不能既是普通字段又是秘密引用：${name}`);
    }
  }

  for (const field of draft.fields) {
    if (!FIELD_NAME_PATTERN.test(field.name)) {
      errors.push(`字段名不合法（需匹配 [A-Za-z_][A-Za-z0-9_.-]{0,127}）：${field.name}`);
      continue;
    }
    if (field.removed) {
      if (field.original !== null) {
        fields[field.name] = { op: 'delete' };
      }
      continue;
    }
    if (field.original === null && field.text === '') {
      errors.push(`新字段 ${field.name} 需要一个值（删除请使用删除按钮）。`);
      continue;
    }
    if (field.original !== null && field.text === displayValue(field.original)) {
      continue;
    }
    if (isMaskOrPlaceholder(field.text)) {
      errors.push(`掩码或占位符不能作为普通值提交：${field.name}（星号与 changeme 等占位词会被服务端拒绝）。`);
      continue;
    }
    fields[field.name] = { op: 'set', value: parseFieldText(field.text, field.original) };
  }

  for (const secret of draft.secrets) {
    if (!FIELD_NAME_PATTERN.test(secret.name)) {
      errors.push(`秘密名不合法（需匹配 [A-Za-z_][A-Za-z0-9_.-]{0,127}）：${secret.name}`);
      continue;
    }
    if (secret.op === 'keep') {
      continue;
    }
    if (secret.op === 'delete') {
      secrets[secret.name] = { op: 'delete' };
      continue;
    }
    if (secret.replaceVersionId === '') {
      errors.push(`请选择 ${secret.name} 要指向的秘密版本。`);
      continue;
    }
    if (secret.replaceVersionId === secret.originalVersionId) {
      continue;
    }
    secrets[secret.name] = { op: 'set', secretVersionId: secret.replaceVersionId };
  }

  if (errors.length === 0 && Object.keys(fields).length === 0 && Object.keys(secrets).length === 0) {
    errors.push('没有任何修改可保存；无变化的提交会被服务端以 409 拒绝。');
  }

  // Belt and braces: the display mask must never reach a request body.
  const serialized = JSON.stringify({ fields, secrets });
  if (serialized.includes(SECRET_MASK) || serialized.includes('****')) {
    return { input: null, errors: [...errors, '内部错误：草稿中包含掩码字符，已拒绝提交。'] };
  }

  if (errors.length > 0) {
    return { input: null, errors };
  }
  return {
    input: { relativePath: draft.relativePath, baseVersion: draft.baseVersion, fields, secrets },
    errors: [],
  };
}
