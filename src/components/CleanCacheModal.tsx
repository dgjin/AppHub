/**
 * Clean-cache modal: the real two-step cleanup flow of /api/v1.
 *
 * Step 1 freezes a cleanup plan. Only the server allowlist of cache directory
 * names can be requested (a caller never supplies a path); the response is a
 * versioned plan with an expiry and per-item estimates.
 * Step 2 confirms that exact frozen plan once (planId + plan version) and the
 * server enqueues a cleanup job.
 *
 * The runner stage in this repository does not execute CLEANUP yet: a
 * confirmed job is frozen as UNKNOWN / RUNNER_TYPE_UNSUPPORTED without
 * deleting anything. The UI states that instead of pretending space was
 * freed.
 */

import React, { useEffect, useState } from 'react';
import {
  X,
  PackageX,
  CheckCircle2,
  AlertTriangle,
  RefreshCw,
  HardDrive,
  Info,
  Snowflake,
  ShieldCheck,
} from 'lucide-react';
import type { Project } from '../types';
import { api } from '../api/endpoints';
import type { CleanupPlanView } from '../api/types';
import { describeError, isApiError } from '../api/client';
import { formatBytes } from '../utils';
import { JobStatusPanel } from './JobStatusPanel';

interface CleanCacheModalProps {
  project: Project | null;
  isOpen: boolean;
  onClose: () => void;
  onConfirmed: (result: { jobId: string; status: string }) => void;
}

/** Server-owned allowlist: only these cache directory names can be targeted. */
const CACHE_TARGETS = [
  'node_modules',
  '.next',
  'dist',
  'build',
  'target',
  '__pycache__',
  '.venv',
  'venv',
  '.cache',
  '.turbo',
  'coverage',
  '.pytest_cache',
  '.nuxt',
  '.mypy_cache',
];

function targetDesc(name: string): string {
  switch (name) {
    case 'node_modules':
      return 'Node.js 第三方依赖包（通常占用最大空间）';
    case '.next':
      return 'Next.js 构建缓存';
    case '.nuxt':
      return 'Nuxt 构建产物';
    case 'dist':
    case 'build':
      return '打包产物目录';
    case '.cache':
    case '.turbo':
      return '构建工具中间态缓存';
    case '__pycache__':
    case '.pytest_cache':
    case '.mypy_cache':
      return 'Python 字节码 / 测试 / 类型检查缓存';
    case '.venv':
    case 'venv':
      return 'Python 虚拟环境';
    case 'target':
      return 'Rust / Maven 编译产物目录';
    case 'coverage':
      return '覆盖率报告输出目录';
    default:
      return '构建缓存目录';
  }
}

export const CleanCacheModal: React.FC<CleanCacheModalProps> = ({
  project,
  isOpen,
  onClose,
  onConfirmed,
}) => {
  const projectId = project?.id ?? null;

  const [selectedTargets, setSelectedTargets] = useState<string[]>([]);
  const [plan, setPlan] = useState<CleanupPlanView | null>(null);
  const [planError, setPlanError] = useState<string | null>(null);
  const [isPlanning, setIsPlanning] = useState<boolean>(false);
  const [isConfirming, setIsConfirming] = useState<boolean>(false);
  const [confirmError, setConfirmError] = useState<string | null>(null);
  const [confirmed, setConfirmed] = useState<{ jobId: string; status: string } | null>(null);

  // Reset everything each time the modal is (re)opened for a project.
  useEffect(() => {
    if (isOpen) {
      setSelectedTargets([]);
      setPlan(null);
      setPlanError(null);
      setIsPlanning(false);
      setIsConfirming(false);
      setConfirmError(null);
      setConfirmed(null);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isOpen, projectId]);

  if (!isOpen || !project || !projectId) return null;

  const toggleTarget = (name: string) => {
    setSelectedTargets(prev =>
      prev.includes(name) ? prev.filter(t => t !== name) : [...prev, name]
    );
  };

  const freezePlan = async () => {
    if (selectedTargets.length === 0) return;
    setIsPlanning(true);
    setPlanError(null);
    setConfirmError(null);
    setConfirmed(null);
    try {
      const created = await api.cleanup.createPlan(projectId, selectedTargets);
      setPlan(created);
    } catch (error) {
      setPlanError(describeError(error));
    } finally {
      setIsPlanning(false);
    }
  };

  const confirmPlan = async () => {
    if (!plan) return;
    setIsConfirming(true);
    setConfirmError(null);
    try {
      const accepted = await api.cleanup.confirm(projectId, plan.planId, plan.version);
      setConfirmed(accepted);
      onConfirmed(accepted);
    } catch (error) {
      if (isApiError(error) && (error.status === 409 || error.status === 410 || error.code === 'PLAN_EXPIRED')) {
        setConfirmError('计划已被消费、过期或不再有效（服务端拒绝）。请重新冻结一份清理计划。');
      } else {
        setConfirmError(describeError(error));
      }
    } finally {
      setIsConfirming(false);
    }
  };

  const planExpired = plan ? new Date(plan.expiresAt).getTime() < Date.now() : false;
  const hasBlockedItems = Boolean(plan && plan.items.some(item => item.errorCode));

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/80 backdrop-blur-sm animate-in fade-in duration-200">
      <div className="bg-slate-900 border border-slate-800 rounded-2xl w-full max-w-xl shadow-2xl overflow-hidden flex flex-col max-h-[90vh]">

        {/* Header */}
        <div className="px-6 py-4 border-b border-slate-800 flex items-center justify-between bg-slate-950/70">
          <div className="flex items-center gap-3">
            <div className="p-2.5 rounded-xl bg-amber-500/10 border border-amber-500/20 text-amber-400">
              <PackageX className="w-5 h-5" />
            </div>
            <div>
              <div className="flex items-center gap-2">
                <h3 className="text-base font-bold text-white">清理缓存 / 依赖目录</h3>
                <span className="px-2 py-0.5 rounded text-[10px] font-mono uppercase bg-slate-800 text-slate-300 border border-slate-700">
                  {project.ecosystem}
                </span>
              </div>
              <p className="text-xs text-slate-400 truncate max-w-sm mt-0.5" title={project.path}>
                {project.name} · <span className="font-mono text-[11px] text-slate-500">{project.path}</span>
              </p>
            </div>
          </div>

          <button
            onClick={onClose}
            className="p-1.5 text-slate-400 hover:text-white rounded-lg hover:bg-slate-800 transition-colors"
          >
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Content Body */}
        <div className="p-6 overflow-y-auto space-y-5 flex-1">

          {planError && (
            <div className="p-3 bg-red-950/60 border border-red-500/40 rounded-xl text-xs text-red-300 flex items-start gap-2">
              <AlertTriangle className="w-4 h-4 text-red-400 shrink-0 mt-0.5" />
              <span>{planError}</span>
            </div>
          )}
          {confirmError && (
            <div className="p-3 bg-red-950/60 border border-red-500/40 rounded-xl text-xs text-red-300 flex items-start gap-2">
              <AlertTriangle className="w-4 h-4 text-red-400 shrink-0 mt-0.5" />
              <span>{confirmError}</span>
            </div>
          )}

          {confirmed ? (
            /* Confirmed view: the task exists; its real state is polled, not assumed. */
            <div className="py-2 space-y-4 animate-in zoom-in-95 duration-200">
              <div className="text-center space-y-2">
                <div className="w-14 h-14 bg-indigo-500/10 border border-indigo-500/30 rounded-full flex items-center justify-center mx-auto text-indigo-400 shadow-lg shadow-indigo-500/10">
                  <CheckCircle2 className="w-8 h-8" />
                </div>
                <h4 className="text-lg font-bold text-white">清理计划已确认，任务已入队</h4>
                <p className="text-xs text-slate-400 font-mono">
                  确认只代表任务已受理（入队状态 {confirmed.status}）；任务的真实状态与错误码按下方实时读取。
                </p>
              </div>

              <JobStatusPanel jobId={confirmed.jobId} compact />

              <div className="p-3 bg-amber-950/40 border border-amber-500/30 rounded-xl text-xs text-slate-300 text-left flex items-start gap-2.5 max-w-md mx-auto">
                <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
                <div>
                  <p className="font-medium text-amber-200">本阶段不会删除任何文件</p>
                  <p className="text-slate-400 text-[11px] mt-0.5 leading-relaxed">
                    当前 Runner 未实现 CLEANUP 执行：任务会被冻结为 UNKNOWN / RUNNER_TYPE_UNSUPPORTED，
                    缓存目录保持原样，磁盘空间不会释放（上方状态面板会如实显示终态与错误码）。
                    待 CLEANUP 执行面落地后，同一计划流才会真正生效。
                  </p>
                </div>
              </div>
            </div>
          ) : plan ? (
            /* Frozen plan view: exact plan + single confirmation */
            <div className="space-y-4">
              <div className="bg-slate-950 border border-slate-800 rounded-xl p-4 space-y-2">
                <div className="flex items-center justify-between">
                  <span className="text-xs font-semibold text-white flex items-center gap-1.5">
                    <Snowflake className="w-3.5 h-3.5 text-indigo-400" />
                    已冻结的清理计划
                  </span>
                  <span className="text-[10px] font-mono px-2 py-0.5 rounded bg-indigo-950/70 text-indigo-300 border border-indigo-700/50">
                    plan #{plan.planId} · v{plan.version}
                  </span>
                </div>
                <div className="grid grid-cols-2 gap-2 text-[11px] font-mono text-slate-400">
                  <span>创建人: {plan.createdBy}</span>
                  <span>创建于: {plan.createdAt}</span>
                  <span>过期于: {plan.expiresAt}</span>
                  <span>
                    估算释放:{' '}
                    {plan.estimatedBytes != null ? formatBytes(plan.estimatedBytes) : '未提供'}
                  </span>
                </div>
              </div>

              <div className="space-y-2">
                <div className="flex items-center justify-between text-xs">
                  <span className="text-slate-300 font-medium flex items-center gap-1.5">
                    <HardDrive className="w-3.5 h-3.5 text-slate-400" />
                    计划条目（{plan.items.length}）
                  </span>
                </div>
                <div className="bg-slate-950 border border-slate-800 rounded-xl divide-y divide-slate-800/60 overflow-hidden max-h-56 overflow-y-auto">
                  {plan.items.map(item => (
                    <div key={item.itemNo} className="p-3 flex items-center justify-between gap-3">
                      <div className="min-w-0">
                        <div className="text-xs font-mono font-bold text-white flex items-center gap-2">
                          <span>{item.target}</span>
                          {item.errorCode ? (
                            <span className="px-1.5 py-0.2 rounded text-[9px] bg-red-950/80 text-red-300 border border-red-800/40">
                              不可用 · {item.errorCode}
                            </span>
                          ) : (
                            <span className="px-1.5 py-0.2 rounded text-[9px] bg-emerald-950/80 text-emerald-300 border border-emerald-800/40">
                              已快照
                            </span>
                          )}
                        </div>
                        <div className="text-[11px] font-mono text-slate-400 truncate mt-0.5">
                          {item.relativePath}
                        </div>
                      </div>
                      <span className="font-mono font-semibold text-xs text-amber-400 shrink-0">
                        {item.estimatedBytes != null ? formatBytes(item.estimatedBytes) : '—'}
                      </span>
                    </div>
                  ))}
                </div>
              </div>

              <div className="p-3 bg-slate-950/60 border border-slate-800/80 rounded-xl text-xs text-slate-400 space-y-1">
                <div className="text-slate-300 font-medium flex items-center gap-1.5">
                  <Info className="w-3.5 h-3.5 text-indigo-400" />
                  单次确认说明
                </div>
                <p className="text-[11px] leading-relaxed">
                  确认会一次性消费该计划（planId + 计划版本）；过期或已被消费的计划会被服务端拒绝。
                  计划只覆盖上方列出的允许目录，不涉及源码、Git 记录与配置文件。
                </p>
                {hasBlockedItems && (
                  <p className="text-[11px] leading-relaxed text-amber-300">
                    注意：存在标记为「不可用」的条目（快照失败），Runner 执行时会按计划冻结时的状态处理。
                  </p>
                )}
              </div>

              {planExpired && (
                <div className="p-3 bg-amber-950/40 border border-amber-500/30 rounded-xl text-xs text-amber-300 flex items-start gap-2">
                  <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
                  <span>该计划已过期，确认会被服务端拒绝。请返回上一步重新冻结计划。</span>
                </div>
              )}
            </div>
          ) : (
            /* Target selection view */
            <div className="space-y-4">

              {project.process.status === 'running' && (
                <div className="p-3 bg-amber-950/40 border border-amber-500/30 rounded-xl text-xs text-amber-300 flex items-start gap-2.5">
                  <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
                  <div>
                    <span className="font-semibold">当前项目正在运行</span>
                    <p className="text-slate-400 text-[11px] mt-0.5">
                      清理计划不会自动停止进程；执行面落地前不会删除任何文件。若需停机请提交「停止」任务（由 Runner 核验进程身份后确认终止）。
                    </p>
                  </div>
                </div>
              )}

              <div className="space-y-2">
                <div className="flex items-center justify-between text-xs">
                  <span className="text-slate-300 font-medium flex items-center gap-1.5">
                    <HardDrive className="w-3.5 h-3.5 text-slate-400" />
                    选择要纳入计划的缓存目录（服务端白名单）
                  </span>
                  <button
                    onClick={() =>
                      setSelectedTargets(prev =>
                        prev.length === CACHE_TARGETS.length ? [] : [...CACHE_TARGETS]
                      )
                    }
                    className="text-[11px] text-indigo-400 hover:underline font-mono"
                  >
                    {selectedTargets.length === CACHE_TARGETS.length ? '全不选' : '全选'}
                  </button>
                </div>

                <div className="bg-slate-950 border border-slate-800 rounded-xl divide-y divide-slate-800/60 overflow-hidden max-h-72 overflow-y-auto">
                  {CACHE_TARGETS.map(name => {
                    const isChecked = selectedTargets.includes(name);
                    return (
                      <label
                        key={name}
                        className="p-3 flex items-center justify-between gap-3 hover:bg-slate-900/50 cursor-pointer transition-colors"
                      >
                        <div className="flex items-center gap-3 min-w-0">
                          <input
                            type="checkbox"
                            checked={isChecked}
                            onChange={() => toggleTarget(name)}
                            className="w-4 h-4 rounded border-slate-700 bg-slate-800 text-indigo-600 focus:ring-indigo-500"
                          />
                          <div className="min-w-0">
                            <div className="text-xs font-mono font-bold text-white">
                              {name}
                            </div>
                            <div className="text-[11px] text-slate-400 truncate mt-0.5">
                              {targetDesc(name)}
                            </div>
                          </div>
                        </div>
                      </label>
                    );
                  })}
                </div>
                <p className="text-[10px] font-mono text-slate-500">
                  目录大小与是否存在的快照由服务端在冻结计划时计算，界面不估算、不展示占位数字。
                </p>
              </div>

            </div>
          )}

        </div>

        {/* Footer Actions */}
        <div className="px-6 py-4 border-t border-slate-800 bg-slate-950/80 flex items-center justify-between gap-3">
          {confirmed ? (
            <button
              type="button"
              onClick={onClose}
              className="ml-auto px-5 py-2 bg-indigo-600 hover:bg-indigo-500 text-white rounded-xl text-xs font-semibold shadow-sm transition-all"
            >
              完成
            </button>
          ) : plan ? (
            <>
              <button
                type="button"
                onClick={() => {
                  setPlan(null);
                  setConfirmError(null);
                }}
                disabled={isConfirming}
                className="px-4 py-2 bg-slate-800 hover:bg-slate-700 text-slate-300 rounded-xl text-xs font-medium transition-colors"
              >
                返回重新冻结
              </button>

              <button
                type="button"
                onClick={confirmPlan}
                disabled={isConfirming || planExpired}
                className="px-5 py-2 bg-gradient-to-r from-red-600 to-amber-600 hover:from-red-500 hover:to-amber-500 disabled:from-slate-800 disabled:to-slate-800 disabled:text-slate-500 text-white rounded-xl text-xs font-semibold shadow-lg shadow-red-950/40 flex items-center gap-2 transition-all"
                title="确认会一次性消费该计划；清理执行面尚未实现"
              >
                {isConfirming ? (
                  <>
                    <RefreshCw className="w-4 h-4 animate-spin" />
                    <span>正在确认...</span>
                  </>
                ) : (
                  <>
                    <ShieldCheck className="w-4 h-4" />
                    <span>确认该计划（单次生效）</span>
                  </>
                )}
              </button>
            </>
          ) : (
            <>
              <button
                type="button"
                onClick={onClose}
                disabled={isPlanning}
                className="px-4 py-2 bg-slate-800 hover:bg-slate-700 text-slate-300 rounded-xl text-xs font-medium transition-colors"
              >
                取消
              </button>

              <button
                type="button"
                onClick={freezePlan}
                disabled={isPlanning || selectedTargets.length === 0}
                className="px-5 py-2 bg-indigo-600 hover:bg-indigo-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-xl text-xs font-semibold shadow-sm flex items-center gap-2 transition-all"
              >
                {isPlanning ? (
                  <>
                    <RefreshCw className="w-4 h-4 animate-spin" />
                    <span>正在冻结计划...</span>
                  </>
                ) : (
                  <>
                    <Snowflake className="w-4 h-4" />
                    <span>冻结清理计划（{selectedTargets.length} 项）</span>
                  </>
                )}
              </button>
            </>
          )}
        </div>

      </div>
    </div>
  );
};
