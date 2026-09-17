/**
 * Root scan modal (ADMIN surface).
 *
 * Roots and scans are real /api/v1 endpoints: GET/POST /roots and
 * POST /roots/{rootId}/scans. All three require ADMIN on the server; when a
 * non-admin opens this modal the 403 is shown verbatim instead of a fake list.
 * A scan is an asynchronous task - the modal reports the accepted jobId and
 * status, it never claims the scan already finished.
 */

import React, { useCallback, useEffect, useState } from 'react';
import { X, Radar, RefreshCw, FolderSearch, ShieldAlert, Plus } from 'lucide-react';
import { api } from '../api/endpoints';
import type { RootView } from '../api/types';
import { describeError, isApiError } from '../api/client';

interface ScanRootsModalProps {
  isOpen: boolean;
  onClose: () => void;
  onNotify: (message: string, tone: 'success' | 'error') => void;
}

export const ScanRootsModal: React.FC<ScanRootsModalProps> = ({ isOpen, onClose, onNotify }) => {
  const [roots, setRoots] = useState<RootView[] | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [isForbidden, setIsForbidden] = useState(false);
  const [isLoading, setIsLoading] = useState(false);
  const [scanningId, setScanningId] = useState<string | null>(null);

  const [name, setName] = useState('');
  const [path, setPath] = useState('');
  const [isCreating, setIsCreating] = useState(false);

  const load = useCallback(async () => {
    setIsLoading(true);
    setLoadError(null);
    setIsForbidden(false);
    try {
      const page = await api.roots.list();
      setRoots(page.items);
    } catch (error) {
      setRoots(null);
      if (isApiError(error) && error.status === 403) {
        setIsForbidden(true);
      } else {
        setLoadError(describeError(error));
      }
    } finally {
      setIsLoading(false);
    }
  }, []);

  useEffect(() => {
    if (isOpen) {
      void load();
    }
  }, [isOpen, load]);

  if (!isOpen) return null;

  const triggerScan = async (root: RootView) => {
    setScanningId(root.id);
    try {
      const accepted = await api.roots.scan(root.id);
      onNotify(
        `已接受扫描任务：根 #${root.id}「${root.name}」任务 ${accepted.jobId}（状态 ${accepted.status}）。` +
          '扫描在 Runner 中异步执行，完成后项目列表需手动刷新。',
        'success',
      );
    } catch (error) {
      onNotify(describeError(error), 'error');
    } finally {
      setScanningId(null);
    }
  };

  const submitRoot = async (e: React.FormEvent) => {
    e.preventDefault();
    setIsCreating(true);
    try {
      const created = await api.roots.create({ name: name.trim(), path: path.trim() });
      onNotify(`已注册根 #${created.id}「${created.name}」（路径由服务端按 OS 允许根校验存储）。`, 'success');
      setName('');
      setPath('');
      await load();
    } catch (error) {
      onNotify(describeError(error), 'error');
    } finally {
      setIsCreating(false);
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-sm animate-fadeIn">
      <div className="bg-slate-900 border border-slate-700/80 rounded-2xl w-full max-w-2xl shadow-2xl overflow-hidden flex flex-col max-h-[85vh]">

        {/* Header */}
        <div className="px-5 py-4 border-b border-slate-800 flex items-center justify-between bg-slate-950/60">
          <div className="flex items-center gap-2.5">
            <div className="p-2 bg-cyan-500/10 border border-cyan-500/30 rounded-xl text-cyan-400">
              <Radar className="w-5 h-5" />
            </div>
            <div>
              <h2 className="text-sm font-bold text-white">根目录扫描</h2>
              <p className="text-[11px] text-slate-400">
                GET/POST /roots 与 POST /roots/{'{rootId}'}/scans（服务端要求 ADMIN 权限）
              </p>
            </div>
          </div>
          <div className="flex items-center gap-2">
            <button
              onClick={() => void load()}
              disabled={isLoading}
              className="p-1.5 text-slate-400 hover:text-white hover:bg-slate-800 rounded-lg transition-colors disabled:opacity-50"
              title="重新拉取根列表"
            >
              <RefreshCw className={`w-4 h-4 ${isLoading ? 'animate-spin' : ''}`} />
            </button>
            <button
              onClick={onClose}
              className="p-1.5 text-slate-400 hover:text-white hover:bg-slate-800 rounded-lg transition-colors"
            >
              <X className="w-5 h-5" />
            </button>
          </div>
        </div>

        <div className="flex-1 overflow-y-auto p-5 space-y-5 text-xs text-slate-300">

          {/* Forbidden / error states - truthful, no fabricated list */}
          {isForbidden && (
            <div className="bg-amber-500/10 border border-amber-500/30 rounded-xl p-4 flex items-start gap-3">
              <ShieldAlert className="w-5 h-5 text-amber-400 shrink-0 mt-0.5" />
              <div className="space-y-1">
                <p className="font-semibold text-amber-300">服务端拒绝了根目录查询（403）</p>
                <p className="text-[11px] text-slate-400 leading-relaxed">
                  根目录注册表与扫描均为 ADMIN 权限面；当前账户不具备该权限，本面板不会展示任何根数据。
                  如需扫描，请使用具有 ADMIN 全局权限的账户登录。
                </p>
              </div>
            </div>
          )}

          {loadError && (
            <div className="bg-red-500/10 border border-red-500/30 rounded-xl p-4">
              <p className="font-semibold text-red-300">加载根列表失败</p>
              <p className="text-[11px] text-slate-400 mt-1">{loadError}</p>
            </div>
          )}

          {/* Registered roots */}
          {roots && (
            <div className="space-y-2">
              <div className="flex items-center justify-between">
                <h3 className="font-semibold text-slate-200 flex items-center gap-1.5">
                  <FolderSearch className="w-4 h-4 text-cyan-400" />
                  已注册根（{roots.length}）
                </h3>
                <span className="text-[10px] font-mono text-slate-500">
                  路径显示仅为展示，不作为授权依据
                </span>
              </div>

              {roots.length === 0 && (
                <p className="text-slate-500 bg-slate-950/60 border border-slate-800 rounded-xl p-4">
                  尚未注册任何根目录。可在下方注册第一个根，随后触发扫描。
                </p>
              )}

              {roots.map(root => (
                <div
                  key={root.id}
                  className="bg-slate-950 border border-slate-800 rounded-xl px-4 py-3 flex flex-col sm:flex-row sm:items-center justify-between gap-3"
                >
                  <div className="min-w-0 space-y-1">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="font-bold text-white font-mono">根 #{root.id}</span>
                      <span className="text-slate-200">{root.name}</span>
                      <span
                        className={`px-1.5 py-0.2 text-[10px] rounded font-mono border ${
                          root.enabled
                            ? 'bg-emerald-500/10 text-emerald-400 border-emerald-500/20'
                            : 'bg-slate-800 text-slate-400 border-slate-700'
                        }`}
                      >
                        {root.enabled ? 'enabled' : 'disabled'}
                      </span>
                    </div>
                    <p className="text-[11px] font-mono text-slate-500 truncate">{root.canonicalPath}</p>
                  </div>

                  <button
                    onClick={() => void triggerScan(root)}
                    disabled={scanningId === root.id || !root.enabled}
                    className="flex items-center gap-1.5 px-3 py-1.5 bg-cyan-600 hover:bg-cyan-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-medium transition-colors shrink-0 self-start sm:self-center"
                    title={root.enabled ? '提交扫描任务（幂等，异步执行）' : '根已禁用，服务端会拒绝扫描'}
                  >
                    <Radar className="w-3.5 h-3.5" />
                    <span>{scanningId === root.id ? '提交中...' : '触发扫描'}</span>
                  </button>
                </div>
              ))}
            </div>
          )}

          {/* Register a new root */}
          <form onSubmit={submitRoot} className="border-t border-slate-800 pt-4 space-y-3">
            <h3 className="font-semibold text-slate-200 flex items-center gap-1.5">
              <Plus className="w-4 h-4 text-indigo-400" />
              注册新根
            </h3>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <div>
                <label className="block text-slate-400 mb-1">名称</label>
                <input
                  type="text"
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                  placeholder="例如: 工作区"
                  maxLength={100}
                  required
                  className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white placeholder-slate-500 focus:border-cyan-500 focus:outline-none"
                />
              </div>
              <div>
                <label className="block text-slate-400 mb-1">服务器路径（仅根注册接受路径）</label>
                <input
                  type="text"
                  value={path}
                  onChange={(e) => setPath(e.target.value)}
                  placeholder="/Users/you/workspace"
                  maxLength={4096}
                  required
                  className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white font-mono placeholder-slate-500 focus:border-cyan-500 focus:outline-none"
                />
              </div>
            </div>
            <p className="text-[10px] text-slate-500 leading-relaxed">
              路径由服务端按 OS 允许根校验后注册；本表单不做任何客户端“安全检查”的虚假承诺。
            </p>
            <div className="flex justify-end">
              <button
                type="submit"
                disabled={isCreating || !name.trim() || !path.trim()}
                className="px-4 py-2 bg-indigo-600 hover:bg-indigo-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-xl font-medium transition-colors"
              >
                {isCreating ? '注册中...' : '注册根'}
              </button>
            </div>
          </form>
        </div>
      </div>
    </div>
  );
};
