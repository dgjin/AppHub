/**
 * AI assistant modal (real endpoint edition).
 *
 * POST /api/v1/ai/explanations is implemented by the backend: the server derives its own
 * minimal, redacted context (project name/ecosystem, and for a job its stored observations
 * plus the newest redacted, byte-bounded output tail), so this panel never sends logs,
 * paths, secrets or configuration. The reply is untrusted advice rendered as text only;
 * a timeout or unavailable provider is shown as such and nothing is fabricated locally.
 */

import React, { useEffect, useState } from 'react';
import { Sparkles, X, Bot, ShieldCheck, Send, AlertTriangle, Info } from 'lucide-react';
import { api } from '../api/endpoints';
import { describeError, isApiError } from '../api/client';
import type { ExplanationView } from '../api/types';
import type { Project } from '../types';

interface AiAssistantModalProps {
  isOpen: boolean;
  onClose: () => void;
  selectedProject?: Project | null;
  /** A job of the selected project to attach: stored observations and the redacted newest output tail. */
  contextJobId?: string | null;
}

/** AI-specific failures first; everything else falls back to the shared honest wording. */
export function describeAiError(error: unknown): string {
  if (isApiError(error)) {
    if (error.status === 503) {
      return 'AI 服务未配置或暂不可用（服务端按失败关闭处理，不会返回虚构建议）。';
    }
    if (error.status === 504) {
      return '上游 AI 超时：未生成任何建议，也不会伪造结果。';
    }
    if (error.status === 429) {
      return '已达到 AI 说明配额（按用户与项目两个维度限制），请稍后再试。';
    }
    if (error.status === 404) {
      return '项目或任务不存在，或对当前账户不可见。';
    }
  }
  return describeError(error);
}

export const AiAssistantModal: React.FC<AiAssistantModalProps> = ({
  isOpen,
  onClose,
  selectedProject,
  contextJobId,
}) => {
  const [prompt, setPrompt] = useState('');
  const [isSubmitting, setIsSubmitting] = useState(false);
  const [result, setResult] = useState<ExplanationView | null>(null);
  const [error, setError] = useState<string | null>(null);

  // A freshly opened panel (or a project switch) never shows a previous answer.
  useEffect(() => {
    if (isOpen) {
      setPrompt('');
      setResult(null);
      setError(null);
      setIsSubmitting(false);
    }
  }, [isOpen, selectedProject?.id]);

  if (!isOpen) return null;

  const canSubmit = Boolean(selectedProject) && prompt.trim().length > 0 && !isSubmitting;

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    if (!canSubmit || !selectedProject) {
      return;
    }
    setIsSubmitting(true);
    setError(null);
    setResult(null);
    try {
      const explanation = await api.ai.explain(selectedProject.id, prompt.trim(), contextJobId ?? null);
      setResult(explanation);
    } catch (failure) {
      setError(describeAiError(failure));
    } finally {
      setIsSubmitting(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 bg-slate-950/80 backdrop-blur-sm flex items-center justify-center p-4">
      <div className="bg-slate-900 border border-slate-800 rounded-2xl w-full max-w-2xl shadow-2xl overflow-hidden flex flex-col max-h-[85vh]">

        {/* Header */}
        <div className="px-5 py-4 border-b border-slate-800 flex items-center justify-between bg-slate-950">
          <div className="flex items-center gap-2.5">
            <div className="p-2 bg-gradient-to-br from-purple-500 to-indigo-600 rounded-xl text-white">
              <Sparkles className="w-5 h-5" />
            </div>
            <div>
              <h2 className="text-sm font-bold text-white">AppHub AI 项目助手</h2>
              <p className="text-xs text-slate-400">只读建议（/api/v1/ai/explanations），不会执行任何操作</p>
            </div>
          </div>
          <button onClick={onClose} className="text-slate-400 hover:text-white" aria-label="关闭">
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Content */}
        <div className="p-5 flex-1 overflow-y-auto space-y-4">

          {selectedProject ? (
            <div className="p-3 bg-slate-950/60 border border-slate-800 rounded-xl text-xs font-mono text-slate-300 space-y-1">
              <div>
                <span className="text-purple-400 font-bold">当前上下文:</span> {selectedProject.name} (
                {selectedProject.ecosystem})
              </div>
              {contextJobId && (
                <div className="text-slate-400">
                  将附带任务 #{contextJobId} 的存储态（类型/状态/退出码）与其最新日志尾部（服务端脱敏、限量）。
                </div>
              )}
            </div>
          ) : (
            <div className="bg-slate-950 border border-slate-800 rounded-xl p-5 text-center space-y-3">
              <div className="w-12 h-12 rounded-2xl bg-purple-500/10 border border-purple-500/20 text-purple-400 flex items-center justify-center mx-auto">
                <Bot className="w-6 h-6" />
              </div>
              <h3 className="text-sm font-bold text-white">请先选择一个项目</h3>
              <p className="text-xs text-slate-400 max-w-md mx-auto leading-relaxed">
                说明请求必须绑定到一个已授权的项目（可选附带该项目的某个任务）。请从项目详情中打开本面板。
              </p>
            </div>
          )}

          {selectedProject && (
            <form onSubmit={submit} className="space-y-3">
              <textarea
                value={prompt}
                onChange={(event) => setPrompt(event.target.value)}
                maxLength={8000}
                rows={3}
                placeholder="例如：这个项目最近一次任务为什么失败？给出排查步骤。"
                className="w-full bg-slate-950 border border-slate-800 focus:border-purple-500/60 rounded-xl p-3 text-xs text-slate-200 placeholder:text-slate-500 outline-none resize-y"
              />
              <div className="flex items-center justify-between gap-3">
                <div className="text-[11px] text-slate-500 flex items-start gap-1.5">
                  <Info className="w-3.5 h-3.5 shrink-0 mt-0.5" />
                  <span>
                    发送内容 = 服务端派生的最少上下文（项目名/生态、任务存储态、脱敏且限量的日志尾部）；
                    不含绝对路径、秘密或配置原文。密钥仅保存在后端。
                  </span>
                </div>
                <button
                  type="submit"
                  disabled={!canSubmit}
                  className="shrink-0 px-3 py-1.5 bg-purple-600 hover:bg-purple-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-medium flex items-center gap-1.5"
                >
                  <Send className="w-3.5 h-3.5" />
                  {isSubmitting ? '请求中…' : '获取建议'}
                </button>
              </div>
            </form>
          )}

          {error && (
            <div className="p-3 bg-red-500/10 border border-red-500/30 rounded-xl text-xs text-red-300 flex items-start gap-2">
              <AlertTriangle className="w-4 h-4 shrink-0 mt-0.5" />
              <span>{error}</span>
            </div>
          )}

          {result && (
            <div className="space-y-3">
              {result.contextTruncated && (
                <div className="p-2.5 bg-amber-500/10 border border-amber-500/30 rounded-xl text-[11px] text-amber-300">
                  日志上下文已截断：仅发送了最新的限量字节，越早的输出未包含在内。
                </div>
              )}
              <div className="bg-slate-950 border border-slate-800 rounded-xl p-4 space-y-3">
                <div className="flex items-center gap-2 text-xs text-slate-400">
                  <Bot className="w-4 h-4 text-purple-400" />
                  <span>AI 建议（不可信文本，仅供人工参考）</span>
                </div>
                <pre className="whitespace-pre-wrap break-words text-xs text-slate-200 leading-relaxed font-sans">
                  {result.text}
                </pre>
                <div className="pt-2 border-t border-slate-800 text-[11px] text-slate-500 font-mono space-y-0.5">
                  <div>traceId: {result.traceId}（与服务器审计记录同值）</div>
                  <div>生成时间: {new Date(result.createdAt).toLocaleString()}</div>
                </div>
              </div>
              <div className="flex items-start gap-2 text-[11px] text-slate-500">
                <ShieldCheck className="w-3.5 h-3.5 shrink-0 mt-0.5 text-emerald-400" />
                <span>
                  以上内容不会自动执行任何命令、git 推送或部署；请人工核对后再自行操作。
                </span>
              </div>
            </div>
          )}

        </div>

      </div>
    </div>
  );
};
