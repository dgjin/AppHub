/**
 * Embedded web preview for a portal entry.
 *
 * The preview URL comes from the portal's externalUrl, or from the port of an
 * observed instance. There is no fallback to the legacy Express dev server
 * (port 3000): when neither source yields a URL the modal states that instead
 * of pointing a frame at a guess.
 */

import React, { useState } from 'react';
import {
  X,
  ExternalLink,
  RefreshCw,
  Copy,
  Check,
  ShieldCheck,
  Globe,
  AlertCircle,
} from 'lucide-react';
import type { Project } from '../types';

interface AppWebPreviewModalProps {
  isOpen: boolean;
  onClose: () => void;
  project: Project | null;
}

export const AppWebPreviewModal: React.FC<AppWebPreviewModalProps> = ({
  isOpen,
  onClose,
  project,
}) => {
  const [copied, setCopied] = useState(false);
  const [iframeKey, setIframeKey] = useState(0);

  if (!isOpen || !project) return null;

  const previewUrl: string | null =
    project.portalConfig?.externalUrl ||
    (project.port != null ? `http://localhost:${project.port}` : null);
  const isRunning = project.process.status === 'running';
  const canPreview = isRunning && previewUrl !== null;

  const handleCopyUrl = () => {
    if (!previewUrl) return;
    navigator.clipboard.writeText(previewUrl);
    setCopied(true);
    setTimeout(() => setCopied(false), 2000);
  };

  const handleRefresh = () => {
    setIframeKey(prev => prev + 1);
  };

  const handleOpenExternal = () => {
    if (!previewUrl) return;
    window.open(previewUrl, '_blank');
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-2 sm:p-4 bg-black/80 backdrop-blur-md animate-fadeIn">
      <div className="bg-slate-900 border border-slate-700/80 rounded-2xl w-full max-w-5xl h-[88vh] flex flex-col shadow-2xl overflow-hidden">

        {/* Browser Top Navigation Bar */}
        <div className="bg-slate-950 px-4 py-3 border-b border-slate-800 flex items-center justify-between gap-3">
          <div className="flex items-center gap-2">
            <span className="w-3 h-3 rounded-full bg-rose-500/80 inline-block"></span>
            <span className="w-3 h-3 rounded-full bg-amber-500/80 inline-block"></span>
            <span className="w-3 h-3 rounded-full bg-emerald-500/80 inline-block"></span>
            <div className="h-4 w-px bg-slate-800 mx-1"></div>
            <div className="flex items-center gap-2">
              <span className="text-xs font-semibold text-white truncate max-w-[200px]">
                {project.portalConfig?.portalTitle || project.name}
              </span>
              <span className={`px-2 py-0.5 text-[10px] font-mono rounded-full border ${
                isRunning
                  ? 'bg-emerald-500/10 text-emerald-400 border-emerald-500/30'
                  : 'bg-amber-500/10 text-amber-400 border-amber-500/30'
              }`}>
                {isRunning ? '服务运行中' : '服务待启动'}
              </span>
            </div>
          </div>

          {/* Omnibar / Address Bar */}
          <div className="flex-1 max-w-xl mx-2 bg-slate-900 border border-slate-800 rounded-lg px-3 py-1.5 flex items-center justify-between gap-2 text-xs font-mono text-slate-300">
            <div className="flex items-center gap-2 overflow-hidden truncate">
              <ShieldCheck className="w-3.5 h-3.5 text-emerald-400 shrink-0" />
              <span className="text-slate-400 select-none">URL:</span>
              <span className="truncate text-white select-all">
                {previewUrl ?? '未配置访问地址'}
              </span>
            </div>
            <div className="flex items-center gap-1.5 shrink-0">
              <button
                onClick={handleCopyUrl}
                disabled={!previewUrl}
                className="p-1 hover:bg-slate-800 disabled:text-slate-600 text-slate-400 hover:text-white rounded transition-colors"
                title="复制访问链接"
              >
                {copied ? <Check className="w-3.5 h-3.5 text-emerald-400" /> : <Copy className="w-3.5 h-3.5" />}
              </button>
              <button
                onClick={handleRefresh}
                disabled={!canPreview}
                className="p-1 hover:bg-slate-800 disabled:text-slate-600 text-slate-400 hover:text-white rounded transition-colors"
                title="刷新预览页面"
              >
                <RefreshCw className="w-3.5 h-3.5" />
              </button>
            </div>
          </div>

          {/* Action Buttons */}
          <div className="flex items-center gap-2">
            <button
              onClick={handleOpenExternal}
              disabled={!previewUrl}
              className="flex items-center gap-1.5 px-3 py-1.5 bg-indigo-600 hover:bg-indigo-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-medium transition-colors shadow-sm"
              title="在新标签页独立打开"
            >
              <ExternalLink className="w-3.5 h-3.5" />
              <span className="hidden sm:inline">新标签页打开</span>
            </button>
            <button
              onClick={onClose}
              className="p-1.5 text-slate-400 hover:text-white hover:bg-slate-800 rounded-lg transition-colors"
              title="关闭预览"
            >
              <X className="w-5 h-5" />
            </button>
          </div>
        </div>

        {/* Browser Content Area */}
        <div className="flex-1 bg-slate-950 relative overflow-hidden flex flex-col">
          {canPreview ? (
            <div className="w-full h-full flex flex-col">
              <iframe
                key={iframeKey}
                src={previewUrl ?? undefined}
                title={`Preview ${project.name}`}
                className="w-full h-full border-0 bg-white"
                sandbox="allow-same-origin allow-scripts allow-forms allow-popups"
              />
            </div>
          ) : !previewUrl ? (
            <div className="flex-1 flex flex-col items-center justify-center p-8 text-center bg-slate-900/40">
              <div className="p-4 bg-indigo-500/10 border border-indigo-500/30 rounded-2xl mb-4 text-indigo-400">
                <Globe className="w-10 h-10" />
              </div>
              <h3 className="text-base font-bold text-white mb-2">未配置访问地址</h3>
              <p className="text-xs text-slate-400 max-w-md leading-relaxed">
                该项目的门户未设置 externalUrl，且当前没有观测到的实例端口。请在门户入口配置中填写访问地址，
                或先提交受控任务启动服务、待实例上报端口后再预览。
              </p>
            </div>
          ) : (
            <div className="flex-1 flex flex-col items-center justify-center p-8 text-center bg-slate-900/40">
              <div className="p-4 bg-amber-500/10 border border-amber-500/30 rounded-2xl mb-4 text-amber-400">
                <AlertCircle className="w-10 h-10" />
              </div>
              <h3 className="text-base font-bold text-white mb-2">应用服务当前未运行</h3>
              <p className="text-xs text-slate-400 max-w-md mb-6 leading-relaxed">
                该地址（{previewUrl}）对应的服务没有观测到运行中的实例。可通过「部署与发布」提交一次发布，
                或等待 Runner 上报实例状态后刷新。
              </p>
              <div className="flex items-center gap-3">
                <button
                  onClick={handleOpenExternal}
                  className="px-4 py-2 bg-slate-800 hover:bg-slate-700 text-slate-200 border border-slate-700 rounded-xl text-xs font-medium transition-colors flex items-center gap-2"
                >
                  <Globe className="w-4 h-4 text-indigo-400" />
                  在新窗口尝试访问 ({previewUrl})
                </button>
              </div>
            </div>
          )}
        </div>

        {/* Footer info */}
        <div className="bg-slate-950 px-4 py-2 border-t border-slate-800 flex items-center justify-between text-[11px] text-slate-500 font-mono">
          <div className="flex items-center gap-3">
            <span>框架: {project.framework || project.ecosystem}</span>
            <span>&bull;</span>
            <span>路径: {project.path}</span>
          </div>
          <div className="flex items-center gap-2">
            <span>AppHub 统一应用门户视窗</span>
          </div>
        </div>

      </div>
    </div>
  );
};
