/**
 * Deployment manager: a target-centric view over the real /api/v1 endpoints.
 *
 * Everything shown is read from the server: registered targets (environment,
 * driver, port, health), their observed health and the active release id. The
 * submit form only carries targetId + version label + pinned configVersionId,
 * together with the target's If-Match etag; build/start commands, ports and
 * drivers belong to the registered target and cannot travel with a request.
 *
 * The append-only deploy/rollback history is read from
 * /projects/{id}/deployments (releases embedded, newest first), and every
 * sensitive submission (deploy, rollback) goes through an explicit two-step
 * confirmation before it is sent.
 */

import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  Rocket,
  RefreshCw,
  RotateCcw,
  HeartPulse,
  Server,
  ShieldCheck,
  Globe,
  Layers,
  ExternalLink,
  AlertTriangle,
  History,
  Activity,
} from 'lucide-react';
import type { Project } from '../types';
import { api, type DeployInput } from '../api/endpoints';
import type { ConfigVersionView, DeploymentView, TargetView } from '../api/types';
import { describeError, isApiError } from '../api/client';
import { createLatestGuard } from '../api/draftGuard';
import { healthText, healthTone } from '../utils';
import { DeploymentStatusBadge, formatUtc } from './JobStatusPanel';

interface DeploymentManagerViewProps {
  projects: Project[];
  /** Resolves to null on acceptance, otherwise the failure text shown inline. */
  onSubmitDeploy: (project: Project, input: DeployInput, targetEtag: string) => Promise<string | null>;
  onHealthCheck: (targetId: string) => Promise<void>;
  /** Resolves to null on acceptance, otherwise the failure text shown inline. */
  onRollback: (targetId: string, releaseId: string, targetEtag: string) => Promise<string | null>;
  onOpenWebPreview: (project: Project) => void;
  isLoading: boolean;
}

/** Mirrors the server wire policy for rollback/release identifiers. */
const RELEASE_ID_PATTERN = /^[1-9][0-9]{0,18}$/;
/** Mirrors the server wire policy for artifact version labels. */
const VERSION_LABEL_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
/**
 * GET /config-versions is scoped to one root-relative path (required query
 * parameter); `.env` is the canonical structured-config path in the contract.
 */
const DEFAULT_CONFIG_PATH = '.env';

function environmentBadge(environment: string): string {
  switch ((environment ?? '').toUpperCase()) {
    case 'PRODUCTION':
      return 'bg-rose-500/10 text-rose-400 border-rose-500/30';
    case 'STAGING':
      return 'bg-amber-500/10 text-amber-400 border-amber-500/30';
    case 'DOCKER':
      return 'bg-cyan-500/10 text-cyan-400 border-cyan-500/30';
    default:
      return 'bg-indigo-500/10 text-indigo-400 border-indigo-500/30';
  }
}

export const DeploymentManagerView: React.FC<DeploymentManagerViewProps> = ({
  projects,
  onSubmitDeploy,
  onHealthCheck,
  onRollback,
  onOpenWebPreview,
  isLoading,
}) => {
  const [selectedProjectId, setSelectedProjectId] = useState<string>('');
  const [envFilter, setEnvFilter] = useState<string>('ALL');

  const [targets, setTargets] = useState<TargetView[] | null>(null);
  const [targetsError, setTargetsError] = useState<string | null>(null);
  const [configVersions, setConfigVersions] = useState<ConfigVersionView[]>([]);
  const [configPath, setConfigPath] = useState<string>(DEFAULT_CONFIG_PATH);
  const [configPathInput, setConfigPathInput] = useState<string>(DEFAULT_CONFIG_PATH);
  const [configMissingPath, setConfigMissingPath] = useState<string | null>(null);
  const [isLoadingConfigs, setIsLoadingConfigs] = useState<boolean>(false);

  const [deployTargetId, setDeployTargetId] = useState<string>('');
  const [deployVersion, setDeployVersion] = useState<string>('');
  const [deployConfigId, setDeployConfigId] = useState<string>('');
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);
  const [formError, setFormError] = useState<string | null>(null);

  const [busyTargetId, setBusyTargetId] = useState<string | null>(null);
  const [rollbackInputs, setRollbackInputs] = useState<Record<string, string>>({});

  // Append-only deploy/rollback history (server records; no optimistic rows).
  const [deployments, setDeployments] = useState<DeploymentView[] | null>(null);
  const [deploymentsError, setDeploymentsError] = useState<string | null>(null);
  const [isLoadingDeployments, setIsLoadingDeployments] = useState<boolean>(false);
  // Two-step confirmation: nothing is sent until the exact payload is confirmed.
  const [confirmingDeploy, setConfirmingDeploy] = useState<boolean>(false);
  const [confirmingRollbackTargetId, setConfirmingRollbackTargetId] = useState<string | null>(null);

  // Latest-response guard: a slow target read from a previous project (or an
  // older config path) is dropped instead of being applied over newer state.
  const targetsGuardRef = useRef(createLatestGuard());
  const deploymentsGuardRef = useRef(createLatestGuard());
  const lastGuardProjectIdRef = useRef<string>('');

  // Projects arrive asynchronously; keep the selection valid.
  useEffect(() => {
    if (projects.length === 0) return;
    if (!projects.some(p => p.id === selectedProjectId)) {
      setSelectedProjectId(projects[0].id);
    }
  }, [projects, selectedProjectId]);

  const selectedProject = projects.find(p => p.id === selectedProjectId) ?? null;

  // A different project may follow a different layout; reset the config path
  // to the contract's canonical default when the project changes.
  useEffect(() => {
    setConfigPath(DEFAULT_CONFIG_PATH);
    setConfigPathInput(DEFAULT_CONFIG_PATH);
    setConfigMissingPath(null);
  }, [selectedProjectId]);

  const loadTargets = useCallback(async () => {
    if (!selectedProjectId) return;
    const guard = targetsGuardRef.current;
    const token = guard.next();
    setTargetsError(null);
    let targetItems: TargetView[];
    try {
      targetItems = (await api.projects.targets(selectedProjectId)).items;
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setTargets(null);
      setTargetsError(describeError(error));
      return;
    }
    if (!guard.isCurrent(token)) return;
    setTargets(targetItems);
    setDeployTargetId(prev => (prev && targetItems.some(t => t.id === prev) ? prev : (targetItems[0]?.id ?? '')));
    setConfigMissingPath(null);
    setIsLoadingConfigs(true);
    try {
      const page = await api.projects.configVersions(selectedProjectId, configPath, 0, 100);
      if (!guard.isCurrent(token)) return;
      setConfigVersions(page.items);
      setDeployConfigId(prev => (prev && page.items.some(c => c.id === prev) ? prev : (page.items[0]?.id ?? '')));
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setConfigVersions([]);
      setDeployConfigId('');
      if (isApiError(error) && error.code === 'CONFIG_NOT_FOUND') {
        // No config at that path is a legitimate state, not a failure.
        setConfigMissingPath(configPath);
      } else {
        setTargetsError(describeError(error));
      }
    } finally {
      if (guard.isCurrent(token)) setIsLoadingConfigs(false);
    }
  }, [selectedProjectId, configPath]);

  // Append-only deploy/rollback history of the selected project; the server
  // embeds each release so the version/digest/verified status can be shown
  // without a second lookup.
  const loadDeployments = useCallback(async () => {
    if (!selectedProjectId) return;
    const guard = deploymentsGuardRef.current;
    const token = guard.next();
    setIsLoadingDeployments(true);
    setDeploymentsError(null);
    try {
      const page = await api.deployments.list(selectedProjectId, { size: 20 });
      if (!guard.isCurrent(token)) return;
      setDeployments(page.items);
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setDeployments(null);
      setDeploymentsError(describeError(error));
    } finally {
      if (guard.isCurrent(token)) setIsLoadingDeployments(false);
    }
  }, [selectedProjectId]);

  // Reload whenever the project or the config path changes. Drafts survive a
  // mere reload: only a real project switch clears the version label and the
  // rollback inputs (they belong to the previous target baseline).
  useEffect(() => {
    const projectChanged = lastGuardProjectIdRef.current !== selectedProjectId;
    lastGuardProjectIdRef.current = selectedProjectId;
    setTargets(null);
    setTargetsError(null);
    setConfigVersions([]);
    setDeployTargetId('');
    setDeployConfigId('');
    setFormError(null);
    setDeployments(null);
    setDeploymentsError(null);
    setIsLoadingDeployments(false);
    setConfirmingDeploy(false);
    setConfirmingRollbackTargetId(null);
    if (projectChanged) {
      setDeployVersion('');
      setRollbackInputs({});
    }
    loadTargets();
    loadDeployments();
  }, [loadTargets, loadDeployments, selectedProjectId]);

  if (projects.length === 0) {
    return (
      <div className="text-center py-20 bg-slate-900/50 border border-slate-800 rounded-2xl">
        <Rocket className="w-10 h-10 text-slate-600 mx-auto mb-3" />
        <h3 className="text-base font-bold text-slate-300">没有可见的部署项目</h3>
        <p className="text-xs text-slate-400 mt-2 max-w-md mx-auto">
          当前账户没有已授权的项目。项目与部署目标都以服务端记录为准，界面不会虚构任何发布历史。
        </p>
      </div>
    );
  }

  // Sensitive submissions are two-step: the first click only validates the
  // draft and opens an inline confirmation of the exact payload; nothing is
  // sent until the operator confirms that payload a second time.
  const requestDeployConfirmation = () => {
    const target = (targets ?? []).find(t => t.id === deployTargetId) ?? null;
    if (!target) {
      setFormError('请先选择一个部署目标（target）。');
      return;
    }
    const version = deployVersion.trim();
    if (!VERSION_LABEL_PATTERN.test(version)) {
      setFormError('版本标签必须匹配 [A-Za-z0-9][A-Za-z0-9._-]{0,127}（与服务端规则一致）。');
      return;
    }
    if (!deployConfigId) {
      setFormError('发布必须固定一个配置版本（configVersionId），当前项目没有可选的配置版本。');
      return;
    }
    setFormError(null);
    setConfirmingDeploy(true);
  };

  const performDeploy = async () => {
    if (!selectedProject) return;
    const target = (targets ?? []).find(t => t.id === deployTargetId) ?? null;
    const version = deployVersion.trim();
    if (!target || !VERSION_LABEL_PATTERN.test(version) || !deployConfigId) {
      setConfirmingDeploy(false);
      return;
    }
    setIsSubmitting(true);
    setFormError(null);
    try {
      const failure = await onSubmitDeploy(selectedProject, { targetId: target.id, version, configVersionId: deployConfigId }, target.etag);
      if (failure) {
        // Refused: keep the version draft; the reload below refreshes the
        // target ETag so a retry after 412 carries the current baseline.
        setFormError(failure);
      } else {
        setDeployVersion('');
      }
      setConfirmingDeploy(false);
      await loadTargets();
      await loadDeployments();
    } finally {
      setIsSubmitting(false);
    }
  };

  const runHealthCheck = async (targetId: string) => {
    setBusyTargetId(targetId);
    try {
      await onHealthCheck(targetId);
      await loadTargets();
      await loadDeployments();
    } finally {
      setBusyTargetId(null);
    }
  };

  const requestRollbackConfirmation = (target: TargetView) => {
    const releaseId = (rollbackInputs[target.id] ?? '').trim();
    if (!RELEASE_ID_PATTERN.test(releaseId)) {
      setFormError('releaseId 必须是十进制正整数（与服务端标识规则一致）。');
      return;
    }
    setFormError(null);
    setConfirmingRollbackTargetId(target.id);
  };

  const performRollback = async (target: TargetView) => {
    const releaseId = (rollbackInputs[target.id] ?? '').trim();
    if (!RELEASE_ID_PATTERN.test(releaseId)) {
      setConfirmingRollbackTargetId(null);
      return;
    }
    setBusyTargetId(target.id);
    setFormError(null);
    try {
      const failure = await onRollback(target.id, releaseId, target.etag);
      if (failure) {
        // Refused: keep the releaseId draft and refresh the target so the next
        // attempt uses the current ETag instead of looping on 412.
        setFormError(`目标 #${target.id} 回滚被拒绝：${failure}`);
      } else {
        setRollbackInputs(prev => ({ ...prev, [target.id]: '' }));
      }
      setConfirmingRollbackTargetId(null);
      await loadTargets();
      await loadDeployments();
    } finally {
      setBusyTargetId(null);
    }
  };

  // A history row's verified release can be named as the rollback target; the
  // flow then continues through the same two-step confirmation.
  const rollbackFromHistory = (deployment: DeploymentView) => {
    if (!deployment.releaseId) return;
    const target = (targets ?? []).find(t => t.id === deployment.targetId);
    if (!target) {
      setDeploymentsError(
        `目标 #${deployment.targetId} 当前不在目标列表中（未加载或未注册），无法从此条目发起回滚。`,
      );
      return;
    }
    setDeploymentsError(null);
    setFormError(null);
    setRollbackInputs(prev => ({ ...prev, [target.id]: deployment.releaseId as string }));
    setConfirmingRollbackTargetId(target.id);
  };

  const environments = Array.from(
    new Set((targets ?? []).map(t => (t.environment ?? '').toUpperCase()).filter(Boolean))
  );
  const filteredTargets =
    envFilter === 'ALL'
      ? targets ?? []
      : (targets ?? []).filter(t => (t.environment ?? '').toUpperCase() === envFilter);

  const activeReleases = (targets ?? []).filter(t => t.activeReleaseId).length;

  return (
    <div className="space-y-6">

      {/* Header */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <div className="p-2.5 rounded-2xl bg-gradient-to-br from-indigo-500/10 to-purple-500/10 border border-indigo-500/20 text-indigo-400">
            <Rocket className="w-5 h-5" />
          </div>
          <div>
            <h2 className="text-lg font-bold text-white tracking-tight">部署与发布管理</h2>
            <p className="text-xs text-slate-400">
              目标（target）注册、发布提交、健康检查与回滚；所有状态均来自服务端记录。
            </p>
          </div>
        </div>
        <button
          onClick={loadTargets}
          className="self-start sm:self-auto flex items-center gap-1.5 px-3 py-1.5 bg-slate-800/80 hover:bg-slate-800 text-slate-300 border border-slate-700 rounded-xl text-xs font-medium transition-colors"
        >
          <RefreshCw className={`w-3.5 h-3.5 ${isLoading || targets === null ? 'animate-spin text-indigo-400' : ''}`} />
          <span>刷新目标状态</span>
        </button>
      </div>

      {/* Contract note */}
      <div className="bg-indigo-950/40 border border-indigo-800/50 rounded-xl p-3.5 flex items-start gap-2.5">
        <ShieldCheck className="w-4 h-4 text-indigo-400 shrink-0 mt-0.5" />
        <p className="text-[11px] text-slate-300 leading-relaxed">
          发布请求只携带目标、版本标签与固定配置版本（附带目标当前 ETag 与幂等键）；健康检查与回滚同样以任务提交，
          由 Runner 执行并回写观测结果。发布历史读取 /projects/&#123;id&#125;/deployments（append-only，release 随行嵌入）；
          发布与回滚在提交前均需显式的二次确认。
        </p>
      </div>

      {/* Selection & filters */}
      <div className="bg-slate-900/80 border border-slate-800 rounded-2xl p-4 shadow-sm space-y-3">
        <div className="flex flex-col md:flex-row md:items-center justify-between gap-3">
          <div className="flex items-center gap-2 w-full md:w-auto">
            <span className="text-xs text-slate-400 font-mono shrink-0">项目:</span>
            <select
              value={selectedProjectId}
              onChange={(e) => setSelectedProjectId(e.target.value)}
              className="bg-slate-950 text-slate-300 text-xs border border-slate-700 rounded-lg px-2.5 py-1.5 focus:outline-none font-mono w-full md:w-72"
            >
              {projects.map(p => (
                <option key={p.id} value={p.id}>
                  {p.name} · {p.ecosystem}
                </option>
              ))}
            </select>
          </div>

          <div className="flex items-center gap-2 flex-wrap">
            <div className="flex items-center gap-1.5">
              <button
                onClick={() => setEnvFilter('ALL')}
                className={`px-3 py-1.5 rounded-lg text-xs font-medium transition-all ${
                  envFilter === 'ALL'
                    ? 'bg-indigo-600 text-white shadow-sm'
                    : 'bg-slate-800/80 text-slate-400 hover:text-slate-200 hover:bg-slate-700/80'
                }`}
              >
                全部环境
              </button>
              {environments.map(env => (
                <button
                  key={env}
                  onClick={() => setEnvFilter(env)}
                  className={`px-3 py-1.5 rounded-lg text-xs font-mono transition-all ${
                    envFilter === env
                      ? 'bg-indigo-600 text-white shadow-sm'
                      : 'bg-slate-800/80 text-slate-400 hover:text-slate-200 hover:bg-slate-700/80'
                  }`}
                >
                  {env}
                </button>
              ))}
            </div>

            {selectedProject?.portalConfig?.externalUrl && (
              <button
                onClick={() => onOpenWebPreview(selectedProject)}
                className="flex items-center gap-1.5 px-3 py-1.5 bg-indigo-600/20 hover:bg-indigo-600 text-indigo-300 hover:text-white border border-indigo-500/30 rounded-lg text-xs font-medium transition-colors"
              >
                <Globe className="w-3.5 h-3.5" />
                <span>门户预览</span>
              </button>
            )}
          </div>
        </div>

        {targets !== null && (
          <div className="flex items-center gap-3 text-[11px] font-mono text-slate-500">
            <span className="flex items-center gap-1.5">
              <Server className="w-3.5 h-3.5" />
              目标 {targets.length} 个
            </span>
            <span>&bull;</span>
            <span className="flex items-center gap-1.5">
              <Layers className="w-3.5 h-3.5" />
              有活动 release 的目标 {activeReleases} 个
            </span>
            <span>&bull;</span>
            <span>配置版本 {configVersions.length} 个</span>
          </div>
        )}
      </div>

      {targetsError && (
        <div className="p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
          {targetsError}
        </div>
      )}
      {formError && (
        <div className="p-2.5 rounded-lg text-xs font-mono bg-amber-950/80 text-amber-300 border border-amber-800">
          {formError}
        </div>
      )}

      {/* Submit form */}
      <div className="bg-slate-950/80 border border-slate-800 rounded-2xl p-5 space-y-4">
        <div className="flex items-center gap-2 pb-3 border-b border-slate-800">
          <Rocket className="w-4 h-4 text-indigo-400" />
          <h3 className="text-sm font-bold text-white">提交发布任务</h3>
        </div>

        {targets === null && !targetsError ? (
          <div className="py-6 text-center text-xs font-mono text-slate-500">正在读取部署目标...</div>
        ) : (targets ?? []).length === 0 ? (
          <div className="py-6 text-center text-xs font-mono text-slate-500 italic">
            该项目尚未注册部署目标（target）。目标由运维在服务端注册后才会出现在这里。
          </div>
        ) : (
          <>
            <div className="grid grid-cols-1 md:grid-cols-3 gap-4 text-xs text-slate-300">
              <div>
                <label className="block text-slate-400 mb-1 font-medium">部署目标（target）</label>
                <select
                  value={deployTargetId}
                  onChange={(e) => setDeployTargetId(e.target.value)}
                  className="w-full px-3 py-2 bg-slate-900 border border-slate-700 rounded-xl text-white font-mono focus:border-indigo-500 focus:outline-none"
                >
                  {(targets ?? []).map(t => (
                    <option key={t.id} value={t.id}>
                      #{t.id} · {t.environment} · :{t.port}
                    </option>
                  ))}
                </select>
              </div>

              <div>
                <label className="block text-slate-400 mb-1 font-medium">版本标签（per-target 唯一）</label>
                <input
                  type="text"
                  value={deployVersion}
                  onChange={(e) => setDeployVersion(e.target.value)}
                  placeholder="例如 2026.09.14-1"
                  className="w-full px-3 py-2 bg-slate-900 border border-slate-700 rounded-xl text-white font-mono placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
                />
              </div>

              <div className="space-y-1.5">
                <label className="block text-slate-400 mb-1 font-medium">固定配置版本（configVersionId）</label>
                <div className="flex items-center gap-1.5">
                  <input
                    type="text"
                    value={configPathInput}
                    onChange={(e) => setConfigPathInput(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') {
                        e.preventDefault();
                        const next = configPathInput.trim();
                        if (next) setConfigPath(next);
                      }
                    }}
                    placeholder="配置相对路径，例如 .env"
                    title="配置版本按项目内相对路径维护；服务端列表要求 relativePath 查询参数"
                    className="flex-1 min-w-0 px-2.5 py-2 bg-slate-900 border border-slate-700 rounded-xl text-white font-mono text-xs placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
                  />
                  <button
                    onClick={() => {
                      const next = configPathInput.trim();
                      if (next) setConfigPath(next);
                    }}
                    disabled={!configPathInput.trim() || configPathInput.trim() === configPath}
                    className="p-2 bg-slate-800 hover:bg-slate-700 text-slate-200 rounded-xl transition-colors disabled:opacity-50"
                    title="按该相对路径重新加载配置版本"
                  >
                    <RefreshCw className={`w-3.5 h-3.5 ${isLoadingConfigs ? 'animate-spin' : ''}`} />
                  </button>
                </div>
                {isLoadingConfigs ? (
                  <p className="text-[11px] font-mono text-slate-500">正在读取 {configPath} 的配置版本...</p>
                ) : configMissingPath ? (
                  <p className="text-[11px] font-mono text-amber-300 bg-amber-950/40 border border-amber-800/50 rounded-lg p-2.5">
                    项目在路径 {configMissingPath} 未登记配置版本（服务端 404 CONFIG_NOT_FOUND），发布无法提交。
                  </p>
                ) : configVersions.length === 0 ? (
                  <p className="text-[11px] font-mono text-amber-300 bg-amber-950/40 border border-amber-800/50 rounded-lg p-2.5">
                    路径 {configPath} 下没有可选的配置版本，发布无法提交。
                  </p>
                ) : (
                  <select
                    value={deployConfigId}
                    onChange={(e) => setDeployConfigId(e.target.value)}
                    className="w-full px-3 py-2 bg-slate-900 border border-slate-700 rounded-xl text-white font-mono focus:border-indigo-500 focus:outline-none"
                  >
                    {configVersions.map(c => (
                      <option key={c.id} value={c.id}>
                        #{c.id} · {c.relativePath} · v{c.versionNo}
                      </option>
                    ))}
                  </select>
                )}
              </div>
            </div>

            {confirmingDeploy ? (
              <div className="border border-amber-600/40 bg-amber-950/30 rounded-xl p-3.5 space-y-3">
                <div className="flex items-start gap-2.5">
                  <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
                  <div className="text-[11px] leading-relaxed text-amber-100 space-y-0.5">
                    <p className="font-semibold">确认敏感操作：提交发布任务（第二步）</p>
                    <p>
                      目标 #{deployTargetId} · 版本「{deployVersion.trim()}」· 配置版本 #{deployConfigId}。
                      Runner 将按目标注册执行构建、切换与健康校验；提交以目标当前 ETag（If-Match）为条件，
                      并携带独立幂等键。
                    </p>
                  </div>
                </div>
                <div className="flex justify-end gap-2">
                  <button
                    onClick={() => setConfirmingDeploy(false)}
                    disabled={isSubmitting}
                    className="px-3 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 rounded-lg text-xs"
                  >
                    取消
                  </button>
                  <button
                    onClick={performDeploy}
                    disabled={isSubmitting}
                    className="flex items-center gap-1.5 px-4 py-1.5 bg-amber-600 hover:bg-amber-500 disabled:bg-slate-800 disabled:text-slate-500 text-white font-semibold rounded-lg text-xs"
                  >
                    {isSubmitting ? (
                      <>
                        <RefreshCw className="w-3.5 h-3.5 animate-spin" />
                        <span>正在提交...</span>
                      </>
                    ) : (
                      <>
                        <Rocket className="w-3.5 h-3.5" />
                        <span>确认提交发布</span>
                      </>
                    )}
                  </button>
                </div>
              </div>
            ) : (
              <div className="flex justify-end pt-2">
                <button
                  onClick={requestDeployConfirmation}
                  disabled={isSubmitting || configVersions.length === 0}
                  className="flex items-center gap-2 px-5 py-2.5 bg-gradient-to-r from-indigo-600 to-purple-600 hover:from-indigo-500 hover:to-purple-500 disabled:from-slate-800 disabled:to-slate-800 disabled:text-slate-500 text-white font-semibold rounded-xl transition-all shadow-lg shadow-indigo-600/20 text-xs"
                >
                  <Rocket className="w-4 h-4" />
                  <span>提交发布任务</span>
                </button>
              </div>
            )}
          </>
        )}
      </div>

      {/* Targets */}
      <div className="space-y-3">
        <div className="flex items-center gap-2">
          <HeartPulse className="w-4 h-4 text-emerald-400" />
          <h4 className="text-xs font-bold text-white">目标状态与操作</h4>
        </div>

        {targets === null ? (
          <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-8 text-center text-slate-500 text-xs font-mono">
            正在读取目标...
          </div>
        ) : filteredTargets.length === 0 ? (
          <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-8 text-center text-slate-500 text-xs">
            {envFilter === 'ALL' ? '没有可操作的目标。' : '该环境下没有目标。'}
          </div>
        ) : (
          <div className="space-y-3">
            {filteredTargets.map(target => (
              <div key={target.id} className="bg-slate-950 border border-slate-800 rounded-xl p-4 space-y-3">
                <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 text-xs">
                  <div className="space-y-1 min-w-0">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="font-bold text-white font-mono">目标 #{target.id}</span>
                      <span className={`px-1.5 py-0.2 text-[10px] rounded border font-mono ${environmentBadge(target.environment)}`}>
                        {target.environment}
                      </span>
                      <span className="px-1.5 py-0.2 text-[10px] rounded bg-slate-800 text-slate-300 border border-slate-700 font-mono">
                        {target.driver}
                      </span>
                      <span className={`px-2 py-0.5 rounded-full font-mono border ${healthTone(target.health.status, target.health.checkedAt)}`}>
                        {healthText(target.health)}
                      </span>
                    </div>
                    <div className="flex items-center gap-3 text-[11px] text-slate-400 font-mono flex-wrap">
                      <span>端口: :{target.port}</span>
                      <span>健康路径: {target.healthPath}</span>
                      <span>超时: {target.healthTimeoutSeconds}s</span>
                      <span>活动 release: {target.activeReleaseId ?? '无'}</span>
                    </div>
                  </div>

                  <div className="shrink-0">
                    <button
                      onClick={() => runHealthCheck(target.id)}
                      disabled={busyTargetId === target.id}
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-emerald-600/90 hover:bg-emerald-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-medium"
                    >
                      <HeartPulse className="w-3.5 h-3.5" />
                      <span>健康检查</span>
                    </button>
                  </div>
                </div>

                <div className="border-t border-slate-800/70 pt-3 space-y-2">
                  {confirmingRollbackTargetId === target.id ? (
                    <div className="border border-amber-600/40 bg-amber-950/30 rounded-xl p-3 space-y-2.5">
                      <div className="flex items-start gap-2.5">
                        <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
                        <div className="text-[11px] leading-relaxed text-amber-100 space-y-0.5">
                          <p className="font-semibold">确认敏感操作：回滚目标 #{target.id}（第二步）</p>
                          <p>
                            切换到 release #{rollbackInputs[target.id]?.trim() || '—'}。服务端会校验该 release
                            属于此目标且已通过验证（release.verified）；回滚不重建产物，直接切换并执行真实健康校验。
                            提交以目标当前 ETag（If-Match）为条件。
                          </p>
                        </div>
                      </div>
                      <div className="flex justify-end gap-2">
                        <button
                          onClick={() => setConfirmingRollbackTargetId(null)}
                          disabled={busyTargetId === target.id}
                          className="px-3 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 rounded-lg text-xs"
                        >
                          取消
                        </button>
                        <button
                          onClick={() => performRollback(target)}
                          disabled={busyTargetId === target.id}
                          className="flex items-center gap-1.5 px-3.5 py-1.5 bg-amber-600 hover:bg-amber-500 disabled:bg-slate-800 disabled:text-slate-500 text-white font-semibold rounded-lg text-xs"
                        >
                          <RotateCcw className="w-3.5 h-3.5" />
                          <span>{busyTargetId === target.id ? '正在提交...' : '确认回滚'}</span>
                        </button>
                      </div>
                    </div>
                  ) : (
                    <div className="flex flex-col sm:flex-row sm:items-center gap-2">
                      <span className="text-[11px] font-mono text-slate-400 shrink-0">回滚到 releaseId:</span>
                      <input
                        type="text"
                        value={rollbackInputs[target.id] ?? ''}
                        onChange={(e) => setRollbackInputs(prev => ({ ...prev, [target.id]: e.target.value }))}
                        placeholder="例如 42（十进制）"
                        className="w-40 px-2.5 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-white placeholder-slate-500 focus:border-amber-500 focus:outline-none"
                      />
                      <button
                        onClick={() => requestRollbackConfirmation(target)}
                        disabled={busyTargetId === target.id}
                        className="flex items-center gap-1 px-2.5 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 hover:text-amber-400 rounded-lg text-xs transition-colors"
                        title="进入回滚确认；第二步提交时以目标当前 ETag（If-Match）为条件"
                      >
                        <RotateCcw className="w-3 h-3" />
                        <span>回滚</span>
                      </button>
                      <span className="text-[10px] font-mono text-slate-500">
                        回滚需二次确认；服务端校验：release 必须属于该目标且为已验证历史。
                      </span>
                    </div>
                  )}
                </div>
              </div>
            ))}
          </div>
        )}
      </div>

      {/* Append-only deploy/rollback history (server records, newest first) */}
      <div className="space-y-3">
        <div className="flex items-center justify-between">
          <div className="flex items-center gap-2">
            <History className="w-4 h-4 text-indigo-400" />
            <h4 className="text-xs font-bold text-white">发布历史（append-only）</h4>
          </div>
          <button
            onClick={loadDeployments}
            disabled={isLoadingDeployments}
            className="p-1 hover:bg-slate-800 text-slate-400 hover:text-white rounded transition-colors disabled:opacity-50"
            title="重新读取发布历史"
          >
            <RefreshCw className={`w-3.5 h-3.5 ${isLoadingDeployments ? 'animate-spin' : ''}`} />
          </button>
        </div>

        {deploymentsError && (
          <div className="p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
            {deploymentsError}
          </div>
        )}

        {deployments === null && !deploymentsError ? (
          <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-6 text-center text-xs font-mono text-slate-500">
            正在读取发布历史...
          </div>
        ) : deployments && deployments.length === 0 ? (
          <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-6 text-center text-xs font-mono text-slate-500 italic">
            该项目还没有发布/回滚记录。提交一次发布任务后，记录会以服务端写入为准出现在这里。
          </div>
        ) : (
          <div className="space-y-2">
            {(deployments ?? []).map(deployment => (
              <div key={deployment.id} className="bg-slate-950 border border-slate-800 rounded-xl p-3 space-y-2">
                <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2 text-xs">
                  <div className="flex items-center gap-2 flex-wrap min-w-0">
                    <span className="font-bold text-white font-mono">#{deployment.id}</span>
                    <DeploymentStatusBadge status={deployment.status} />
                    <span className="px-1.5 py-0.2 text-[10px] rounded bg-slate-800 text-slate-300 border border-slate-700 font-mono">
                      {deployment.operation === 'ROLLBACK' ? '回滚' : deployment.operation === 'DEPLOY' ? '发布' : deployment.operation}
                    </span>
                    <span className="text-[11px] font-mono text-slate-400">目标 #{deployment.targetId}</span>
                    <span className="px-1.5 py-0.2 text-[10px] rounded bg-indigo-500/10 text-indigo-300 border border-indigo-500/20 font-mono">
                      provenance: {deployment.provenance}
                    </span>
                  </div>
                  <span className="text-[10px] font-mono text-slate-500 shrink-0">
                    {formatUtc(deployment.createdAt)}
                  </span>
                </div>

                <div className="text-[11px] font-mono text-slate-400 flex flex-wrap gap-x-3 gap-y-1">
                  {deployment.release ? (
                    <>
                      <span>release #{deployment.release.id} · {deployment.release.version}</span>
                      <span className={deployment.release.verified ? 'text-emerald-300' : 'text-amber-300'}>
                        verified: {deployment.release.verified ? 'true' : 'false'}
                      </span>
                      <span className="truncate max-w-full" title={deployment.release.artifactDigest}>
                        digest {deployment.release.artifactDigest.slice(0, 23)}…
                      </span>
                    </>
                  ) : (
                    <span>release: —（保持现状或无产物）</span>
                  )}
                  {deployment.configVersionId && <span>配置版本 #{deployment.configVersionId}</span>}
                  {deployment.requestedBy && <span>请求人 {deployment.requestedBy}</span>}
                  {deployment.errorCode && <span className="text-rose-300">错误码 {deployment.errorCode}</span>}
                  {deployment.finishedAt && <span>结束于 {formatUtc(deployment.finishedAt)}</span>}
                </div>

                <div className="flex items-center gap-2 flex-wrap">
                  {deployment.jobId && (
                    <span className="flex items-center gap-1 px-2.5 py-1 bg-slate-900 text-slate-400 rounded-lg text-[11px] font-mono border border-slate-800">
                      <Activity className="w-3 h-3" />
                      任务 #{deployment.jobId}（日志见项目详情）
                    </span>
                  )}
                  {deployment.release && deployment.release.verified && (
                    <button
                      onClick={() => rollbackFromHistory(deployment)}
                      disabled={busyTargetId === deployment.targetId}
                      className="flex items-center gap-1 px-2.5 py-1 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 hover:text-amber-400 rounded-lg text-[11px] font-mono transition-colors"
                      title="以该 release 为目标进入回滚确认（只带入 releaseId，第二步仍需显式确认）"
                    >
                      <RotateCcw className="w-3 h-3" />
                      <span>回滚到此 release</span>
                    </button>
                  )}
                </div>
              </div>
            ))}
          </div>
        )}

        <p className="text-[10px] font-mono text-slate-500 leading-relaxed">
          历史记录为 append-only 的服务端行；当前活动 release 以各目标卡片的 activeReleaseId 为准。
          未被验证（verified: false）的 release 不提供回滚入口，服务端也会拒绝未验证 release 的回滚。
        </p>
      </div>

      <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-3 flex items-start gap-2">
        <ExternalLink className="w-3.5 h-3.5 text-slate-500 shrink-0 mt-0.5" />
        <p className="text-[11px] font-mono text-slate-500 leading-relaxed">
          发布与回滚的任务状态、健康观测与活动 release 均以服务端记录为准；界面不做乐观推断，也不展示占位历史。
        </p>
      </div>

    </div>
  );
};
