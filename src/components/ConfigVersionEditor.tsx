/**
 * Structured configuration editor for one root-relative path (`.env`).
 *
 * The original environment file is never readable: /files refuses `.env` with
 * 403 before touching the filesystem. Editing therefore goes through the
 * structured config-versions flow, where the server only accepts non-secret
 * scalars for fields and exact version ids for secret references.
 *
 * Display and draft rules enforced here (and covered by tests):
 * - secret references render as bullets; the draft only carries keep /
 *   replace(secretVersionId) / delete, so a mask can never be written back;
 * - editing ordinary fields never touches secret entries, and unchanged
 *   entries are omitted (the server reads omitted keys as keep);
 * - saving uses the aggregate baseVersion as a CAS; a concurrent change is
 *   answered with an honest 409 and a reload instead of a partial save;
 * - plaintext is never fetched: the audited reveal endpoint exists but this
 *   editor does not call it.
 */

import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { KeyRound, Plus, RefreshCw, Save, Trash2 } from 'lucide-react';
import { api } from '../api/endpoints';
import type { ConfigVersionPageView, ConfigVersionView, SecretMeta } from '../api/types';
import { describeError, isApiError } from '../api/client';
import {
  SECRET_MASK,
  buildConfigChangeRequest,
  buildDraft,
  draftIsDirty,
  type ConfigDraft,
  type ConfigSecretDraft,
} from '../api/configDraft';

interface ConfigVersionEditorProps {
  projectId: string;
  /** Defaults to `.env`, the canonical structured-config path in the contract. */
  relativePath?: string;
}

type EditorState = 'loading' | 'ready' | 'creating' | 'error';

export const ConfigVersionEditor: React.FC<ConfigVersionEditorProps> = ({
  projectId,
  relativePath = '.env',
}) => {
  const [state, setState] = useState<EditorState>('loading');
  const [page, setPage] = useState<ConfigVersionPageView | null>(null);
  const [head, setHead] = useState<ConfigVersionView | null>(null);
  const [secrets, setSecrets] = useState<SecretMeta[]>([]);
  const [secretsError, setSecretsError] = useState<string | null>(null);
  const [draft, setDraft] = useState<ConfigDraft | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [isSaving, setIsSaving] = useState<boolean>(false);
  const [newFieldName, setNewFieldName] = useState<string>('');
  const [newFieldValue, setNewFieldValue] = useState<string>('');
  const [addSecretName, setAddSecretName] = useState<string>('');

  const load = useCallback(async (options?: { notice?: string }) => {
    setState('loading');
    setError(null);
    setMessage(options?.notice ?? null);
    let loadedPage: ConfigVersionPageView | null = null;
    try {
      loadedPage = await api.projects.configVersions(projectId, relativePath, 0, 100);
    } catch (notFound) {
      if (isApiError(notFound) && notFound.status === 404 && notFound.code === 'CONFIG_NOT_FOUND') {
        // No config at that path yet is a legitimate starting point, not a failure.
        loadedPage = null;
      } else {
        setState('error');
        setError(describeError(notFound));
        return;
      }
    }
    let secretItems: SecretMeta[] = [];
    setSecretsError(null);
    try {
      secretItems = (await api.projects.secrets(projectId, 0, 100)).items;
    } catch (unreadable) {
      // Without metadata the editor can still keep or delete pinned references,
      // but it cannot offer replaces or new references; say so instead of hiding it.
      setSecretsError(describeError(unreadable));
    }
    const resolvedHead = loadedPage
      ? (loadedPage.items.find(item => item.id === loadedPage.currentVersionId) ?? loadedPage.items[0] ?? null)
      : null;
    setPage(loadedPage);
    setHead(resolvedHead);
    setSecrets(secretItems);
    setDraft(buildDraft(resolvedHead, relativePath, loadedPage?.version ?? 0));
    setState(loadedPage ? 'ready' : 'creating');
  }, [projectId, relativePath]);

  useEffect(() => {
    setNewFieldName('');
    setNewFieldValue('');
    setAddSecretName('');
    load();
  }, [load]);

  const dirty = useMemo(() => (draft ? draftIsDirty(draft) : false), [draft]);

  const updateField = (name: string, patch: Partial<{ text: string; removed: boolean }>) => {
    setDraft(current => current && {
      ...current,
      fields: current.fields.map(field => (field.name === name ? { ...field, ...patch } : field)),
    });
  };

  const removeFieldRow = (name: string) => {
    setDraft(current => current && {
      ...current,
      fields: current.fields.filter(field => field.name !== name),
    });
  };

  const addField = () => {
    const name = newFieldName.trim();
    if (!name || !draft) return;
    if (draft.fields.some(field => field.name === name) || draft.secrets.some(secret => secret.name === name)) {
      setError(`名称 ${name} 已在草稿中（字段与秘密引用不能同名）。`);
      return;
    }
    setError(null);
    setDraft({
      ...draft,
      fields: [...draft.fields, { name, original: null, text: newFieldValue, removed: false }],
    });
    setNewFieldName('');
    setNewFieldValue('');
  };

  const updateSecret = (name: string, patch: Partial<ConfigSecretDraft>) => {
    setDraft(current => current && {
      ...current,
      secrets: current.secrets.map(secret => (secret.name === name ? { ...secret, ...patch } : secret)),
    });
  };

  const addSecretReference = () => {
    const name = addSecretName;
    const meta = secrets.find(item => item.name === name);
    if (!meta || !meta.currentVersionId || !draft) return;
    setDraft({
      ...draft,
      secrets: [...draft.secrets, {
        name,
        originalVersionId: '',
        op: 'replace',
        replaceVersionId: meta.currentVersionId,
      }],
    });
    setAddSecretName('');
  };

  const save = async () => {
    if (!draft) return;
    const built = buildConfigChangeRequest(draft);
    if (!built.input) {
      setMessage(null);
      setError(built.errors.join(' '));
      return;
    }
    setIsSaving(true);
    setError(null);
    setMessage(null);
    try {
      const created = await api.projects.createConfigVersion(projectId, built.input);
      await load({ notice: `已创建不可变配置版本 v${created.versionNo}（${created.contentDigest}）。` });
    } catch (failure) {
      if (isApiError(failure) && failure.status === 409) {
        await load({
          notice: '配置已被其他会话修改（409，baseVersion 不符）；已重新加载最新版本，请重新应用你的修改。',
        });
      } else if (isApiError(failure) && failure.status === 403) {
        setError('服务端拒绝（403）：保存配置版本需要项目 EDIT 权限（MAINTAINER），'
          + `改动秘密引用还需要 SECRET_MANAGE 能力。服务端信息：${failure.detail}`);
      } else {
        setError(describeError(failure));
      }
    } finally {
      setIsSaving(false);
    }
  };

  /** Versions a reference may point to for that name: the live head, plus the pinned one. */
  const replaceCandidates = (secret: ConfigSecretDraft): string[] => {
    const candidates: string[] = [];
    const meta = secrets.find(item => item.name === secret.name);
    if (secret.originalVersionId) {
      candidates.push(secret.originalVersionId);
    }
    if (meta && meta.state === 'SET' && meta.currentVersionId && !candidates.includes(meta.currentVersionId)) {
      candidates.push(meta.currentVersionId);
    }
    if (secret.replaceVersionId && !candidates.includes(secret.replaceVersionId)) {
      candidates.push(secret.replaceVersionId);
    }
    return candidates;
  };

  const addableSecrets = secrets.filter(meta =>
    meta.state === 'SET'
    && meta.currentVersionId
    && !(draft?.secrets ?? []).some(secret => secret.name === meta.name));

  return (
    <div className="space-y-4">

      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 bg-slate-950/60 p-3 border border-slate-800 rounded-xl">
        <div className="flex items-center gap-2 text-xs font-mono text-slate-300 min-w-0">
          <KeyRound className="w-4 h-4 text-indigo-400 shrink-0" />
          <span className="font-bold text-white truncate">{relativePath}</span>
          {state === 'creating' ? (
            <span className="px-1.5 py-0.2 rounded text-[10px] bg-amber-950/70 text-amber-300 border border-amber-700/50">
              尚未登记版本
            </span>
          ) : head ? (
            <span className="px-1.5 py-0.2 rounded text-[10px] bg-emerald-950/70 text-emerald-300 border border-emerald-700/50">
              v{head.versionNo}
            </span>
          ) : null}
        </div>

        <div className="flex items-center gap-2">
          <button
            onClick={() => load()}
            className="flex items-center gap-1.5 px-3 py-1.5 bg-slate-800 hover:bg-slate-700 text-slate-300 rounded-lg text-xs"
            title="丢弃草稿并从服务端重新读取"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${state === 'loading' ? 'animate-spin' : ''}`} />
            <span>重新加载</span>
          </button>
          <button
            onClick={save}
            disabled={isSaving || state === 'loading' || state === 'error' || !dirty}
            className="flex items-center gap-1.5 px-4 py-1.5 bg-emerald-600 hover:bg-emerald-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-semibold"
            title={dirty ? '以 baseVersion 作为 CAS 提交新版本' : '没有未保存的修改'}
          >
            <Save className="w-3.5 h-3.5" />
            <span>{isSaving ? '提交中...' : '保存为新版本'}</span>
          </button>
        </div>
      </div>

      {error && (
        <div className="p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800 whitespace-pre-wrap">
          {error}
        </div>
      )}
      {message && (
        <div className="p-2.5 rounded-lg text-xs font-mono bg-emerald-950/80 text-emerald-300 border border-emerald-800">
          {message}
        </div>
      )}
      {secretsError && (
        <div className="p-2.5 rounded-lg text-xs font-mono bg-amber-950/60 text-amber-200 border border-amber-800/60">
          秘密元数据读取失败（替换/新增引用不可用，已登记引用仍可保持或删除）：{secretsError}
        </div>
      )}

      {state === 'loading' && (
        <div className="py-10 text-center text-xs font-mono text-slate-400">正在读取结构化配置...</div>
      )}

      {state === 'error' && (
        <div className="py-10 text-center text-xs font-mono text-slate-500">
          读取失败；用上方“重新加载”重试。
        </div>
      )}

      {(state === 'ready' || state === 'creating') && draft && (
        <>
          <div className="bg-indigo-950/40 border border-indigo-800/50 rounded-xl p-3.5 flex items-start gap-2.5">
            <KeyRound className="w-4 h-4 text-indigo-400 shrink-0 mt-0.5" />
            <p className="text-[11px] text-slate-300 leading-relaxed">
              原始环境文件不经普通文件接口读取（服务端对 <span className="font-mono">.env</span> 恒定返回 403）。
              普通字段只接受非秘密标量；秘密以引用（名字 + 精确版本 id）保存，界面永远显示为
              <span className="font-mono"> {SECRET_MASK} </span>
              掩码且不可编辑——掩码不会被写回，明文只能通过带审计的 reveal 端点获取（本界面不调用）。
              未变化的条目不会随请求发送（服务端把缺省键视为 keep）。
            </p>
          </div>

          {state === 'ready' && head && (
            <div className="text-[11px] font-mono text-slate-500 flex flex-wrap items-center gap-x-3 gap-y-1">
              <span>当前头版本 #{head.id} · v{head.versionNo}</span>
              <span>digest {head.contentDigest}</span>
              <span>创建于 {head.createdAt}</span>
              <span>共 {page?.total ?? 0} 个不可变版本</span>
              <span>baseVersion（CAS）= {page?.version ?? 0}</span>
            </div>
          )}
          {state === 'creating' && (
            <div className="text-[11px] font-mono text-slate-500">
              该路径尚无配置版本：首次提交将以 baseVersion 0 创建第 1 版；秘密引用只能指向已存在的秘密。
            </div>
          )}

          {/* Ordinary (non-secret) fields */}
          <div className="space-y-2">
            <h3 className="text-xs font-mono font-semibold uppercase text-slate-400 tracking-wider">
              普通字段（非秘密）
            </h3>
            {draft.fields.length === 0 ? (
              <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-4 text-center text-slate-500 text-xs">
                暂无普通字段；在下方添加。
              </div>
            ) : (
              <div className="space-y-1.5">
                {draft.fields.map(field => (
                  <div
                    key={field.name}
                    className={`flex flex-col sm:flex-row sm:items-center gap-2 bg-slate-950 border border-slate-800 rounded-lg px-3 py-2 ${field.removed ? 'opacity-50' : ''}`}
                  >
                    <span className="font-mono text-xs text-indigo-300 w-48 shrink-0 truncate" title={field.name}>
                      {field.name}
                      {field.original === null && (
                        <span className="ml-1.5 text-[10px] text-amber-300">（新增）</span>
                      )}
                    </span>
                    <input
                      type="text"
                      value={field.text}
                      disabled={field.removed}
                      onChange={(e) => updateField(field.name, { text: e.target.value })}
                      placeholder="普通值（非秘密）"
                      className="flex-1 min-w-0 px-2.5 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none disabled:opacity-50"
                    />
                    <div className="flex items-center gap-1.5 shrink-0">
                      {field.original === null ? (
                        <button
                          onClick={() => removeFieldRow(field.name)}
                          className="p-1.5 hover:bg-slate-800 text-slate-400 hover:text-rose-300 rounded-lg"
                          title="移除新增行"
                        >
                          <Trash2 className="w-3.5 h-3.5" />
                        </button>
                      ) : (
                        <button
                          onClick={() => updateField(field.name, { removed: !field.removed })}
                          className={`px-2 py-1 rounded-lg text-[11px] font-mono ${field.removed ? 'bg-slate-700 text-slate-200' : 'bg-slate-800 text-rose-300 hover:bg-slate-700'}`}
                          title={field.removed ? '撤销删除' : '删除该字段（提交 {op:delete}）'}
                        >
                          {field.removed ? '撤销删除' : '删除'}
                        </button>
                      )}
                    </div>
                  </div>
                ))}
              </div>
            )}

            <div className="flex flex-col sm:flex-row sm:items-center gap-2 bg-slate-950/40 border border-dashed border-slate-700 rounded-lg px-3 py-2">
              <input
                type="text"
                value={newFieldName}
                onChange={(e) => setNewFieldName(e.target.value)}
                placeholder="新字段名（如 APP_PORT）"
                className="w-48 shrink-0 px-2.5 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              />
              <input
                type="text"
                value={newFieldValue}
                onChange={(e) => setNewFieldValue(e.target.value)}
                placeholder="值（非秘密）"
                className="flex-1 min-w-0 px-2.5 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              />
              <button
                onClick={addField}
                disabled={!newFieldName.trim()}
                className="flex items-center gap-1 px-3 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-200 rounded-lg text-xs shrink-0"
              >
                <Plus className="w-3.5 h-3.5" />
                <span>添加字段</span>
              </button>
            </div>
          </div>

          {/* Secret references */}
          <div className="space-y-2">
            <h3 className="text-xs font-mono font-semibold uppercase text-slate-400 tracking-wider">
              秘密引用（保持 / 替换 / 删除）
            </h3>
            {draft.secrets.length === 0 ? (
              <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-4 text-center text-slate-500 text-xs">
                暂无秘密引用。替换、删除与新增引用需要 SECRET_MANAGE 能力（服务端校验）。
              </div>
            ) : (
              <div className="space-y-1.5">
                {draft.secrets.map(secret => (
                  <div
                    key={secret.name}
                    className="flex flex-col sm:flex-row sm:items-center gap-2 bg-slate-950 border border-slate-800 rounded-lg px-3 py-2"
                  >
                    <span className="font-mono text-xs text-indigo-300 w-48 shrink-0 truncate" title={secret.name}>
                      {secret.name}
                      {secret.originalVersionId === '' && (
                        <span className="ml-1.5 text-[10px] text-amber-300">（新引用）</span>
                      )}
                    </span>
                    <span className="flex-1 min-w-0 px-2.5 py-1.5 bg-slate-900 border border-slate-800 rounded-lg text-xs font-mono text-slate-400 select-none">
                      {SECRET_MASK}
                    </span>
                    {secret.originalVersionId !== '' && (
                      <span className="text-[10px] font-mono text-slate-500 shrink-0" title="该引用钉住的精确秘密版本 id">
                        钉住 #{secret.originalVersionId}
                      </span>
                    )}
                    <select
                      value={secret.op}
                      onChange={(e) => updateSecret(secret.name, { op: e.target.value as ConfigSecretDraft['op'] })}
                      className="px-2 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-slate-200 focus:border-indigo-500 focus:outline-none shrink-0"
                    >
                      <option value="keep">保持</option>
                      <option value="replace">替换</option>
                      <option value="delete">删除引用</option>
                    </select>
                    {secret.op === 'replace' && (
                      <select
                        value={secret.replaceVersionId}
                        onChange={(e) => updateSecret(secret.name, { replaceVersionId: e.target.value })}
                        className="px-2 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-slate-200 focus:border-indigo-500 focus:outline-none shrink-0"
                        title="只能指向该秘密的精确版本 id；无版本列表端点，候选来自秘密当前头与当前钉住版本"
                      >
                        {replaceCandidates(secret).map(candidateId => (
                          <option key={candidateId} value={candidateId}>
                            version #{candidateId}
                            {candidateId === secret.originalVersionId ? '（当前钉住）' : ''}
                            {candidateId === secrets.find(m => m.name === secret.name)?.currentVersionId ? '（秘密当前头）' : ''}
                          </option>
                        ))}
                      </select>
                    )}
                  </div>
                ))}
              </div>
            )}

            <div className="flex flex-col sm:flex-row sm:items-center gap-2 bg-slate-950/40 border border-dashed border-slate-700 rounded-lg px-3 py-2">
              <select
                value={addSecretName}
                onChange={(e) => setAddSecretName(e.target.value)}
                className="w-64 px-2.5 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-slate-200 focus:border-indigo-500 focus:outline-none"
              >
                <option value="">
                  {addableSecrets.length === 0 ? '没有可引用的秘密（需先在服务端存在且未删除）' : '选择要引用的秘密...'}
                </option>
                {addableSecrets.map(meta => (
                  <option key={meta.id} value={meta.name}>
                    {meta.name} · 当前头 #{meta.currentVersionId}
                  </option>
                ))}
              </select>
              <button
                onClick={addSecretReference}
                disabled={!addSecretName}
                className="flex items-center gap-1 px-3 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-200 rounded-lg text-xs shrink-0"
                title="将以 {op:set, secretVersionId: 当前头} 提交；需要 SECRET_MANAGE"
              >
                <Plus className="w-3.5 h-3.5" />
                <span>新增引用（指向当前头）</span>
              </button>
            </div>
          </div>

          <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-3">
            <p className="text-[11px] font-mono text-slate-500 leading-relaxed">
              提交语义与契约一致：缺省键 = 保持；删除普通字段 = {'{'}op:delete{'}'}；替换/删除秘密引用 =
              {'{'}op:set, secretVersionId{'}'} / {'{'}op:delete{'}'}，需要 SECRET_MANAGE。
              baseVersion 不符（并发修改）返回 409 且不产生部分保存；掩码与占位词（如 changeme）会被服务端 400 拒绝，
              本界面在提交前即拒绝。
            </p>
          </div>
        </>
      )}
    </div>
  );
};
