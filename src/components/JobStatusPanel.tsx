/**
 * Live task state, honestly polled.
 *
 * Reads GET /jobs/{jobId} while the job is non-terminal and renders stored
 * observations only: status, exit code, error code, timestamps and the trace id
 * shared with the audit record. Out-of-order responses are dropped by a
 * LatestGuard; a refresh failure degrades to an explicit note instead of
 * freezing a stale claim, and a state that was never observed stays UNKNOWN.
 *
 * Task status is an execution record. It says nothing about current service
 * health, which is read from the instances panel's most recent real probe.
 */

import React, { useEffect, useRef, useState } from 'react';
import { AlertTriangle, Eye, RefreshCw } from 'lucide-react';
import { api } from '../api/endpoints';
import type { JobView } from '../api/types';
import { describeError } from '../api/client';
import { createLatestGuard } from '../api/draftGuard';

/** No further change is expected in these states; polling stops at the first one. */
const TERMINAL_STATUSES = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'UNKNOWN']);
const POLL_INTERVAL_MS = 2000;

export function isTerminalStatus(status: string | null | undefined): boolean {
  return TERMINAL_STATUSES.has((status ?? '').toUpperCase());
}

export function jobStatusTone(status: string): string {
  switch ((status ?? '').toUpperCase()) {
    case 'SUCCEEDED':
      return 'text-emerald-300 bg-emerald-950/70 border-emerald-600/40';
    case 'RUNNING':
      return 'text-sky-300 bg-sky-950/70 border-sky-600/40';
    case 'QUEUED':
      return 'text-slate-300 bg-slate-900 border-slate-700';
    case 'FAILED':
      return 'text-rose-300 bg-rose-950/70 border-rose-600/40';
    case 'CANCELLED':
      return 'text-amber-300 bg-amber-950/70 border-amber-600/40';
    case 'TIMED_OUT':
      return 'text-amber-300 bg-amber-950/70 border-amber-600/40';
    default:
      return 'text-amber-300 bg-amber-950/70 border-amber-600/40';
  }
}

/** The stored status code plus its plain-language meaning; UNKNOWN is never dressed up. */
export function jobStatusText(status: string): string {
  switch ((status ?? '').toUpperCase()) {
    case 'QUEUED':
      return 'QUEUED · 已入队';
    case 'RUNNING':
      return 'RUNNING · 执行中';
    case 'SUCCEEDED':
      return 'SUCCEEDED · 已成功';
    case 'FAILED':
      return 'FAILED · 失败';
    case 'CANCELLED':
      return 'CANCELLED · 已取消';
    case 'TIMED_OUT':
      return 'TIMED_OUT · 已超时';
    case 'UNKNOWN':
      return 'UNKNOWN · 状态未知（未确认终态）';
    default:
      return status || '未知';
  }
}

export function jobTypeText(type: string): string {
  switch ((type ?? '').toUpperCase()) {
    case 'SCAN':
      return '扫描';
    case 'COMMAND':
      return '命令';
    case 'SERVICE':
      return '服务';
    case 'STOP':
      return '停止';
    case 'CLEANUP':
      return '清理';
    case 'DEPLOY':
      return '发布';
    case 'ROLLBACK':
      return '回滚';
    case 'HEALTH_CHECK':
      return '健康检查';
    default:
      return type || '未知类型';
  }
}

export const JobStatusBadge: React.FC<{ status: string; className?: string }> = ({ status, className }) => (
  <span
    className={`px-2 py-0.5 rounded-full font-mono text-[10px] border whitespace-nowrap ${jobStatusTone(status)} ${
      className ?? ''
    }`}
  >
    {jobStatusText(status)}
  </span>
);

/** DeploymentStatus (contract enum): in-flight stages are BUILDING/STARTING/VERIFYING. */
export function deploymentTone(status: string): string {
  switch ((status ?? '').toUpperCase()) {
    case 'SUCCEEDED':
      return 'text-emerald-300 bg-emerald-950/70 border-emerald-600/40';
    case 'BUILDING':
    case 'STARTING':
    case 'VERIFYING':
      return 'text-sky-300 bg-sky-950/70 border-sky-600/40';
    case 'QUEUED':
      return 'text-slate-300 bg-slate-900 border-slate-700';
    case 'FAILED':
      return 'text-rose-300 bg-rose-950/70 border-rose-600/40';
    default:
      // CANCELLED / TIMED_OUT / UNKNOWN: neither success nor failure is inferred.
      return 'text-amber-300 bg-amber-950/70 border-amber-600/40';
  }
}

export function deploymentStatusText(status: string): string {
  switch ((status ?? '').toUpperCase()) {
    case 'QUEUED':
      return 'QUEUED · 已入队';
    case 'BUILDING':
      return 'BUILDING · 构建中';
    case 'STARTING':
      return 'STARTING · 启动中';
    case 'VERIFYING':
      return 'VERIFYING · 健康校验中';
    case 'SUCCEEDED':
      return 'SUCCEEDED · 已成功';
    case 'FAILED':
      return 'FAILED · 失败';
    case 'CANCELLED':
      return 'CANCELLED · 已取消';
    case 'TIMED_OUT':
      return 'TIMED_OUT · 已超时';
    case 'UNKNOWN':
      return 'UNKNOWN · 状态未知（未确认终态）';
    default:
      return status || '未知';
  }
}

export const DeploymentStatusBadge: React.FC<{ status: string }> = ({ status }) => (
  <span
    className={`px-2 py-0.5 rounded-full font-mono text-[10px] border whitespace-nowrap ${deploymentTone(status)}`}
  >
    {deploymentStatusText(status)}
  </span>
);

/** Stored instants are UTC; the label says so instead of silently localising. */
export function formatUtc(value: string | null | undefined): string {
  if (!value) return '—';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return value;
  return `${date.toISOString().slice(0, 19).replace('T', ' ')} UTC`;
}

interface JobStatusPanelProps {
  jobId: string;
  /** Notified after each applied observation, for list refreshes. */
  onUpdate?: (job: JobView) => void;
  /** Compact layout: status line plus timing/error summary only. */
  compact?: boolean;
}

export const JobStatusPanel: React.FC<JobStatusPanelProps> = ({ jobId, onUpdate, compact = false }) => {
  const [job, setJob] = useState<JobView | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [isRefreshing, setIsRefreshing] = useState<boolean>(false);
  const [reloadKey, setReloadKey] = useState<number>(0);
  const guardRef = useRef(createLatestGuard());
  const onUpdateRef = useRef(onUpdate);
  onUpdateRef.current = onUpdate;

  useEffect(() => {
    if (!jobId) return;
    let cancelled = false;
    let timer: number | undefined;
    const guard = guardRef.current;
    setJob(null);
    setLoadError(null);
    setIsRefreshing(true);
    const tick = async () => {
      const token = guard.next();
      try {
        const view = await api.jobs.get(jobId);
        if (cancelled || !guard.isCurrent(token)) return;
        setJob(view);
        setLoadError(null);
        setIsRefreshing(false);
        onUpdateRef.current?.(view);
        if (!isTerminalStatus(view.status)) {
          timer = window.setTimeout(tick, POLL_INTERVAL_MS);
        }
      } catch (error) {
        if (cancelled || !guard.isCurrent(token)) return;
        setLoadError(describeError(error));
        setIsRefreshing(false);
        // A transient read failure does not freeze the panel: keep polling,
        // but the observation below is the last real one and is labelled so.
        timer = window.setTimeout(tick, POLL_INTERVAL_MS);
      }
    };
    tick();
    return () => {
      cancelled = true;
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [jobId, reloadKey]);

  const isTerminal = isTerminalStatus(job?.status);

  return (
    <div className="bg-slate-950 border border-slate-800 rounded-xl p-3.5 space-y-2.5">
      <div className="flex items-center justify-between gap-2 flex-wrap">
        <div className="flex items-center gap-2 flex-wrap min-w-0">
          <span className="font-mono text-xs font-bold text-white">任务 #{jobId}</span>
          {job && <JobStatusBadge status={job.status} />}
          {job && (
            <span className="px-1.5 py-0.2 rounded text-[10px] font-mono bg-slate-800 text-slate-300 border border-slate-700">
              {jobTypeText(job.type)}
            </span>
          )}
          {job?.cancelRequested && (
            <span className="px-1.5 py-0.2 rounded text-[10px] font-mono bg-amber-950/70 text-amber-300 border border-amber-700/50">
              已收到取消请求（不保证进程已停止）
            </span>
          )}
        </div>

        <div className="flex items-center gap-1.5 shrink-0">
          {isRefreshing && <RefreshCw className="w-3 h-3 text-slate-400 animate-spin" />}
          <button
            onClick={() => setReloadKey(k => k + 1)}
            className="p-1 hover:bg-slate-800 text-slate-400 hover:text-white rounded transition-colors"
            title="立即刷新一次任务状态"
          >
            <RefreshCw className="w-3.5 h-3.5" />
          </button>
        </div>
      </div>

      {!job && !loadError && (
        <div className="py-3 text-center text-[11px] font-mono text-slate-400">正在读取任务状态...</div>
      )}

      {loadError && (
        <div className="p-2 rounded-lg text-[11px] font-mono bg-rose-950/50 text-rose-300 border border-rose-800/60 flex items-start gap-1.5">
          <AlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
          <span>
            状态读取失败：{loadError}
            {job ? '（下方为最近一次真实观测，可能已过期）' : ''}
          </span>
        </div>
      )}

      {job && (
        <>
          <div className={`grid gap-2 text-[11px] font-mono text-slate-400 ${compact ? 'grid-cols-1' : 'grid-cols-2'}`}>
            <span>请求人: {job.requestedBy}</span>
            <span>请求于: {formatUtc(job.requestedAt)}</span>
            <span>开始于: {formatUtc(job.startedAt)}</span>
            <span>结束于: {formatUtc(job.finishedAt)}</span>
            <span>退出码: {job.exitCode != null ? job.exitCode : '—'}</span>
            <span className={job.errorCode ? 'text-rose-300' : ''}>错误码: {job.errorCode ?? '—'}</span>
          </div>

          {job.status.toUpperCase() === 'UNKNOWN' && (
            <div className="p-2 rounded-lg text-[11px] bg-amber-950/40 border border-amber-700/40 text-amber-200 leading-relaxed">
              {job.errorCode === 'RUNNER_TYPE_UNSUPPORTED'
                ? '该任务类型在当前 Runner 中尚未实现执行面（例如 CLEANUP）：任务被冻结为 UNKNOWN，没有任何实际副作用发生。'
                : '终态未被确认（例如进程停止未被确认）：服务端如实冻结为 UNKNOWN，界面不做成功或失败的推断。'}
            </div>
          )}

          <div className="text-[10px] font-mono text-slate-500 leading-relaxed flex items-start gap-1.5">
            <Eye className="w-3 h-3 shrink-0 mt-0.5" />
            <span className="break-all">
              traceId {job.traceId} · 与审计记录（GET /audit-events，仅 ADMIN）同值，可据此关联本次操作的审计条目。
              {isTerminal ? '' : ` 状态每 ${POLL_INTERVAL_MS / 1000}s 重新读取，终态后停止轮询。`}
            </span>
          </div>
        </>
      )}
    </div>
  );
};
