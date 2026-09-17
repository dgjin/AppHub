/**
 * Task console: controlled task submissions only, no PTY.
 *
 * The frozen contract has no interactive terminal endpoint - no PTY channel and
 * no free-form shell execution. What this drawer does instead is the real
 * controlled flow: pick an authorized project, pick one of its registered
 * GENERAL scripts, and submit it through /projects/{id}/commands or /runs,
 * exactly like the one-click runner (same shared helper). The submitted job's
 * stored status is polled from GET /jobs/{jobId} and its output is read as
 * bounded, redacted cursor chunks from /jobs/{jobId}/logs. Nothing here
 * fabricates a prompt, a command line or a live shell.
 */

import React, { useEffect, useRef, useState } from 'react';
import { AlertTriangle, RefreshCw, ShieldCheck, SquareTerminal, Terminal } from 'lucide-react';
import type { Project } from '../types';
import { api } from '../api/endpoints';
import type { ScriptRunAccepted } from '../api/scriptRun';
import { submitRegisteredScript } from '../api/scriptRun';
import { describeError } from '../api/client';
import { JobStatusPanel, isTerminalStatus } from './JobStatusPanel';

interface TerminalDrawerProps {
  isOpen: boolean;
  onClose: () => void;
  /** Authorized projects; each one's registered scripts are the only runnable inputs. */
  projects: Project[];
  /** Notified on acceptance so the app can refresh observed state. */
  onSubmitted?: () => void;
}

const LOG_POLL_INTERVAL_MS = 2000;

export const TerminalDrawer: React.FC<TerminalDrawerProps> = ({ isOpen, onClose, projects, onSubmitted }) => {
  const [projectId, setProjectId] = useState<string>('');
  const [scriptId, setScriptId] = useState<string>('');
  const [isSubmitting, setIsSubmitting] = useState<boolean>(false);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [accepted, setAccepted] = useState<ScriptRunAccepted | null>(null);
  const [logText, setLogText] = useState<string>('');
  const [logState, setLogState] = useState<'idle' | 'loading' | 'streaming' | 'done' | 'error'>('idle');
  const [logError, setLogError] = useState<string | null>(null);
  const [logRefreshKey, setLogRefreshKey] = useState<number>(0);
  const cursorRef = useRef<string | null>(null);
  const jobStatusRef = useRef<string | null>(null);

  // Derived selection: the stored ids fall back to the first valid choice, so a
  // project switch can never leave a foreign script id selected.
  const selectedProject = projects.find(p => p.id === projectId) ?? projects[0] ?? null;
  const scripts = selectedProject?.scripts ?? [];
  const activeScriptId = scripts.some(s => s.id === scriptId) ? scriptId : (scripts[0]?.id ?? '');
  const activeScript = scripts.find(s => s.id === activeScriptId) ?? null;

  // A fresh console per open: nothing from a previous session may look current.
  useEffect(() => {
    if (!isOpen) {
      setSubmitError(null);
      setIsSubmitting(false);
      setAccepted(null);
      setLogText('');
      setLogState('idle');
      setLogError(null);
      setLogRefreshKey(0);
      cursorRef.current = null;
      jobStatusRef.current = null;
    }
  }, [isOpen]);

  // Chunked output of the accepted job. EOF alone is not final while the task
  // still runs (the runner may append more), so reading continues to terminal+EOF.
  useEffect(() => {
    if (!isOpen || !accepted) return;
    let cancelled = false;
    let timer: number | undefined;
    cursorRef.current = null;
    setLogText('');
    setLogError(null);
    setLogState('loading');
    const tick = async () => {
      try {
        const chunk = await api.jobs.logs(accepted.jobId, cursorRef.current);
        if (cancelled) return;
        cursorRef.current = chunk.nextCursor;
        setLogText(prev => prev + chunk.text);
        const finished = chunk.eof && isTerminalStatus(jobStatusRef.current);
        setLogState(finished ? 'done' : 'streaming');
        if (!finished) {
          timer = window.setTimeout(tick, LOG_POLL_INTERVAL_MS);
        }
      } catch (error) {
        if (!cancelled) {
          setLogError(describeError(error));
          setLogState('error');
        }
      }
    };
    tick();
    return () => {
      cancelled = true;
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [isOpen, accepted, logRefreshKey]);

  if (!isOpen) return null;

  const submit = async () => {
    if (!selectedProject || !activeScriptId) return;
    setIsSubmitting(true);
    setSubmitError(null);
    const outcome = await submitRegisteredScript(selectedProject, activeScriptId);
    setIsSubmitting(false);
    if (outcome.result === 'refused') {
      setSubmitError(outcome.reason);
      return;
    }
    jobStatusRef.current = outcome.accepted.status;
    setAccepted(outcome.accepted);
    onSubmitted?.();
  };

  const logStateBadge: Record<typeof logState, { text: string; className: string }> = {
    idle: { text: '未开始', className: 'text-slate-400 bg-slate-900 border-slate-700' },
    loading: { text: '加载中', className: 'text-indigo-300 bg-indigo-950/70 border-indigo-600/40' },
    streaming: { text: '流式读取中', className: 'text-emerald-300 bg-emerald-950/70 border-emerald-600/40' },
    done: { text: '已结束（EOF）', className: 'text-slate-300 bg-slate-900 border-slate-700' },
    error: { text: '读取失败', className: 'text-rose-300 bg-rose-950/70 border-rose-600/40' },
  };

  return (
    <div className="fixed bottom-0 left-0 right-0 z-40 bg-slate-950 border-t border-slate-800 shadow-2xl flex flex-col h-[26rem] transition-all duration-300">

      {/* Header */}
      <div className="px-4 py-2.5 bg-slate-900 border-b border-slate-800 flex items-center justify-between text-xs font-mono">
        <div className="flex items-center gap-2">
          <Terminal className="w-4 h-4 text-amber-400" />
          <span className="font-bold text-white">受控任务控制台</span>
          <span className="px-2 py-0.5 rounded text-[10px] bg-slate-800 text-slate-300 border border-slate-700">
            非交互式 PTY · 仅单次受控任务
          </span>
        </div>

        <button
          onClick={onClose}
          className="px-2 py-1 text-slate-400 hover:text-white rounded hover:bg-slate-800"
          title="关闭面板"
        >
          关闭 ✕
        </button>
      </div>

      {/* Controls */}
      <div className="px-4 py-3 border-b border-slate-800 bg-slate-950/60 flex flex-wrap items-end gap-3">
        <div className="flex flex-col gap-1">
          <label className="text-[10px] font-mono text-slate-500">项目</label>
          <select
            value={selectedProject?.id ?? ''}
            onChange={(e) => {
              setProjectId(e.target.value);
              setScriptId('');
            }}
            disabled={projects.length === 0}
            className="bg-slate-900 text-slate-300 text-xs border border-slate-700 rounded-lg px-2.5 py-1.5 focus:outline-none font-mono max-w-full"
          >
            {projects.length === 0 && <option value="">无可用项目</option>}
            {projects.map(p => (
              <option key={p.id} value={p.id}>
                {p.name}
              </option>
            ))}
          </select>
        </div>

        <div className="flex flex-col gap-1">
          <label className="text-[10px] font-mono text-slate-500">已注册脚本</label>
          <select
            value={activeScriptId}
            onChange={(e) => setScriptId(e.target.value)}
            disabled={scripts.length === 0}
            className="bg-slate-900 text-slate-300 text-xs border border-slate-700 rounded-lg px-2.5 py-1.5 focus:outline-none font-mono max-w-full"
          >
            {scripts.length === 0 && <option value="">该项目没有已注册脚本</option>}
            {scripts.map(s => (
              <option key={s.id} value={s.id}>
                {s.name}
                {s.enabled === false ? '（已禁用）' : ''}
              </option>
            ))}
          </select>
        </div>

        <button
          onClick={submit}
          disabled={isSubmitting || !selectedProject || !activeScriptId}
          className="px-4 py-1.5 bg-indigo-600 hover:bg-indigo-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-semibold flex items-center gap-1.5 transition-colors"
          title="以空参数提交当前版本；需要参数的脚本会被服务端拒绝（错误原样显示）"
        >
          {isSubmitting ? <RefreshCw className="w-3.5 h-3.5 animate-spin" /> : <SquareTerminal className="w-3.5 h-3.5" />}
          <span>{isSubmitting ? '正在提交...' : '提交受控任务'}</span>
        </button>

        {activeScript && (
          <span className="text-[10px] font-mono text-slate-500">
            版本 {activeScript.currentVersionId ?? '—'} · 参数由脚本定义，本控制台以空参数提交
          </span>
        )}
      </div>

      {/* Submission failure */}
      {submitError && (
        <div className="mx-4 mt-2 p-2.5 rounded-lg text-[11px] font-mono bg-red-950/70 text-red-300 border border-red-800 flex items-start gap-2">
          <AlertTriangle className="w-3.5 h-3.5 shrink-0 mt-0.5" />
          <span>提交被拒绝：{submitError}</span>
        </div>
      )}

      {/* Body */}
      <div className="flex-1 p-4 overflow-y-auto space-y-3">
        {!accepted ? (
          <div className="bg-slate-900/70 border border-slate-800 rounded-xl p-4 flex items-start gap-3 max-w-3xl">
            <div className="p-2 rounded-xl bg-amber-500/10 border border-amber-500/20 text-amber-400 shrink-0">
              <Terminal className="w-5 h-5" />
            </div>
            <div className="space-y-1.5">
              <h3 className="text-sm font-bold text-white">这里没有交互式 shell，只有一次性的受控任务</h3>
              <p className="text-xs text-slate-400 leading-relaxed">
                上方选择项目与已注册脚本后提交：服务端会重新校验脚本的启用状态、类型（COMMAND/SERVICE）与敏感类别，
                与项目详情的「一键运行」走完全相同的接口。提交后，本面板展示该任务的真实状态（GET /jobs/&#123;jobId&#125;）
                与其输出（/jobs/&#123;jobId&#125;/logs 游标分块，已脱敏）。
              </p>
              <p className="text-[11px] text-slate-500 font-mono">
                旧版 /api/terminal/exec 自由命令接口不属于迁移后的浏览器请求面，本控制台不提供等价替代。
              </p>
            </div>
          </div>
        ) : (
          <div className="grid grid-cols-1 lg:grid-cols-3 gap-3">
            <div className="lg:col-span-1 space-y-2">
              <JobStatusPanel
                jobId={accepted.jobId}
                onUpdate={(job) => {
                  jobStatusRef.current = job.status;
                }}
              />
              <p className="text-[10px] font-mono text-slate-500 leading-relaxed">
                已提交「{accepted.scriptName}」（{accepted.kind}，版本 {accepted.scriptVersionId}）。
                任务状态由 Runner 写回，界面不做乐观推断；任务成功也不等于服务健康。
              </p>
            </div>

            <div className="lg:col-span-2 space-y-2">
              <div className="flex items-center justify-between">
                <span className="text-[11px] font-mono text-slate-400 flex items-center gap-2">
                  输出
                  <span className={`px-2 py-0.5 rounded font-mono text-[10px] border ${logStateBadge[logState].className}`}>
                    {logStateBadge[logState].text}
                  </span>
                </span>
                <button
                  onClick={() => setLogRefreshKey(k => k + 1)}
                  className="px-2.5 py-1 bg-slate-800 hover:bg-slate-700 text-slate-300 rounded-lg text-[11px] flex items-center gap-1"
                >
                  <RefreshCw className="w-3 h-3" /> 重新读取
                </button>
              </div>

              <div className="bg-slate-950 border border-slate-800 rounded-xl p-3 font-mono text-xs h-[240px] overflow-y-auto">
                {logState === 'error' && logError ? (
                  <div className="text-rose-300 bg-rose-950/50 border border-rose-800/60 rounded-lg p-3">{logError}</div>
                ) : logText === '' ? (
                  <div className="text-slate-500 italic py-8 text-center">
                    {logState === 'loading' ? '正在读取日志块...' : '该任务暂未产生日志输出。'}
                  </div>
                ) : (
                  <pre className="text-slate-200 whitespace-pre-wrap break-all leading-relaxed">{logText}</pre>
                )}
              </div>
            </div>
          </div>
        )}

        <div className="bg-slate-900/40 border border-slate-800 rounded-xl p-3 flex items-start gap-2 max-w-3xl">
          <ShieldCheck className="w-3.5 h-3.5 text-slate-500 shrink-0 mt-0.5" />
          <p className="text-[11px] font-mono text-slate-500 leading-relaxed">
            这是有意的边界：浏览器不能向服务端注入任意命令。所有执行都必须以注册脚本 / 目标发布 / 回滚的形式受控提交，
            输出按任务以游标分块读取并在返回前脱敏。
          </p>
        </div>
      </div>

    </div>
  );
};
