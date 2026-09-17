import React, { useState, useEffect } from 'react';
import { 
  X, 
  Save, 
  Globe, 
  BookOpen, 
  Sparkles, 
  Layers, 
  Tag, 
  CheckCircle2,
  ShieldAlert,
  RefreshCw
} from 'lucide-react';
import { Project, PortalConfig } from '../types';

interface PortalConfigModalProps {
  isOpen: boolean;
  onClose: () => void;
  project: Project | null;
  /** Resolves to null on acceptance, otherwise the failure text shown inline. */
  onSaveConfig: (project: Project, config: PortalConfig) => Promise<string | null>;
  /** Re-reads the server snapshot after a refused (stale) write. */
  onReload?: (project: Project) => Promise<string | null>;
}

export const PortalConfigModal: React.FC<PortalConfigModalProps> = ({
  isOpen,
  onClose,
  project,
  onSaveConfig,
  onReload
}) => {
  const [title, setTitle] = useState('');
  const [description, setDescription] = useState('');
  const [category, setCategory] = useState<'ai' | 'frontend' | 'backend' | 'infra' | 'tools' | 'other'>('frontend');
  const [externalUrl, setExternalUrl] = useState('');
  const [docUrl, setDocUrl] = useState('');
  const [customBadge, setCustomBadge] = useState('');
  const [isPublished, setIsPublished] = useState(true);
  const [isSaving, setIsSaving] = useState(false);
  const [isReloading, setIsReloading] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);

  useEffect(() => {
    if (project) {
      const conf = project.portalConfig;
      setTitle(conf?.portalTitle || project.name);
      setDescription(conf?.portalDescription || project.description || '');
      setCategory(conf?.category || 'frontend');
      setExternalUrl(conf?.externalUrl || '');
      setDocUrl(conf?.docUrl || '');
      setCustomBadge(conf?.customBadge || '');
      setIsPublished(conf?.isPublished ?? true);
      // A new server snapshot (open, or an explicit reload) starts a clean form.
      setSaveError(null);
    }
  }, [project]);

  if (!isOpen || !project) return null;

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setIsSaving(true);
    setSaveError(null);
    try {
      const updatedConf: PortalConfig = {
        portalTitle: title.trim(),
        portalDescription: description.trim(),
        category,
        externalUrl: externalUrl.trim(),
        docUrl: docUrl.trim() || undefined,
        customBadge: customBadge.trim() || undefined,
        isPublished
      };
      const failure = await onSaveConfig(project, updatedConf);
      if (failure) {
        // Refused (validation, 409/412 stale version, network): the modal stays
        // open and the draft is kept - only a real acceptance closes it.
        setSaveError(failure);
        return;
      }
      onClose();
    } finally {
      setIsSaving(false);
    }
  };

  const reloadFromServer = async () => {
    if (!onReload) return;
    setIsReloading(true);
    setSaveError(null);
    const failure = await onReload(project);
    if (failure) {
      setSaveError(failure);
    }
    // On success the parent hands back a fresh snapshot: the [project] effect
    // above re-anchors every field (the draft is dropped deliberately here).
    setIsReloading(false);
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-sm animate-fadeIn">
      <div className="bg-slate-900 border border-slate-700/80 rounded-2xl w-full max-w-lg shadow-2xl overflow-hidden flex flex-col">
        
        {/* Header */}
        <div className="px-5 py-4 border-b border-slate-800 flex items-center justify-between bg-slate-950/60">
          <div className="flex items-center gap-2.5">
            <div className="p-2 bg-indigo-500/10 border border-indigo-500/30 rounded-xl text-indigo-400">
              <Globe className="w-5 h-5" />
            </div>
            <div>
              <h2 className="text-sm font-bold text-white">配置应用门户入口</h2>
              <p className="text-xs text-slate-400 font-mono">{project.name}</p>
            </div>
          </div>
          <button
            onClick={onClose}
            className="p-1.5 text-slate-400 hover:text-white hover:bg-slate-800 rounded-lg transition-colors"
          >
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Form */}
        <form onSubmit={handleSubmit} className="p-5 space-y-4 text-xs text-slate-300">

          {saveError && (
            <div className="flex items-start gap-2 p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
              <ShieldAlert className="w-3.5 h-3.5 shrink-0 mt-0.5" />
              <span>{saveError}</span>
            </div>
          )}

          {/* Portal Title */}
          <div>
            <label className="block text-slate-400 mb-1 font-medium">应用展示名称 (Portal Title)</label>
            <input
              type="text"
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              placeholder="例如: AI 实时监控大屏"
              className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              required
            />
          </div>

          {/* Description */}
          <div>
            <label className="block text-slate-400 mb-1 font-medium">应用业务描述 (Description)</label>
            <textarea
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              placeholder="简述该应用的核心职责、面向用户与主要特性..."
              rows={2}
              className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none resize-none"
            />
          </div>

          {/* Category & Badge */}
          <div className="grid grid-cols-2 gap-3">
            <div>
              <label className="block text-slate-400 mb-1 font-medium">业务分类 (Category)</label>
              <select
                value={category}
                onChange={(e: any) => setCategory(e.target.value)}
                className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white focus:border-indigo-500 focus:outline-none font-sans"
              >
                <option value="ai">AI 智能服务</option>
                <option value="frontend">Web 业务前台</option>
                <option value="backend">微服务与 API 后端</option>
                <option value="infra">基础设施与数据库</option>
                <option value="tools">性能开发工具</option>
                <option value="other">其他应用</option>
              </select>
            </div>

            <div>
              <label className="block text-slate-400 mb-1 font-medium">自定义角标标签 (Custom Badge)</label>
              <input
                type="text"
                value={customBadge}
                onChange={(e) => setCustomBadge(e.target.value)}
                placeholder="例如: 核心引擎 / Beta"
                className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              />
            </div>
          </div>

          {/* Access URL */}
          <div>
            <label className="block text-slate-400 mb-1 font-medium">对外访问 URL (Service URL)</label>
            <div className="relative">
              <input
                type="text"
                value={externalUrl}
                onChange={(e) => setExternalUrl(e.target.value)}
                placeholder="http://localhost:3001 或 https://my-app.internal"
                className="w-full pl-8 pr-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white font-mono placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              />
              <Globe className="w-3.5 h-3.5 text-slate-500 absolute left-2.5 top-3" />
            </div>
            <p className="text-[11px] text-slate-500 mt-1">
              门户卡片点击直达或内嵌预览的地址，默认根据本地监听端口自动推导。
            </p>
          </div>

          {/* Documentation URL */}
          <div>
            <label className="block text-slate-400 mb-1 font-medium">API / 开发者文档链接 (Swagger/Docs)</label>
            <div className="relative">
              <input
                type="text"
                value={docUrl}
                onChange={(e) => setDocUrl(e.target.value)}
                placeholder="例如: http://localhost:8000/docs 或 /swagger"
                className="w-full pl-8 pr-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white font-mono placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              />
              <BookOpen className="w-3.5 h-3.5 text-slate-500 absolute left-2.5 top-3" />
            </div>
          </div>

          {/* Visibility & server-owned fields */}
          <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pt-3 border-t border-slate-800">
            <p className="text-[11px] text-slate-500 leading-relaxed max-w-sm">
              访问权限级别（accessLevel）由服务端策略拥有，不在本表单编辑；保存会以读取时的门户版本作为 If-Match，
              过期编辑会被拒绝（412），被拒时本表单保持打开、草稿不丢。
            </p>

            <div className="flex items-center gap-2 shrink-0">
              <input
                type="checkbox"
                id="isPublished"
                checked={isPublished}
                onChange={(e) => setIsPublished(e.target.checked)}
                className="w-4 h-4 rounded text-indigo-600 bg-slate-950 border-slate-700 focus:ring-0"
              />
              <label htmlFor="isPublished" className="text-slate-300 font-medium cursor-pointer">
                发布至应用门户
              </label>
            </div>
          </div>

          {/* Actions */}
          <div className="flex items-center justify-between gap-3 pt-3 border-t border-slate-800">
            {onReload ? (
              <button
                type="button"
                onClick={reloadFromServer}
                disabled={isSaving || isReloading}
                className="flex items-center gap-1.5 px-3 py-2 bg-slate-800 hover:bg-slate-700 disabled:opacity-50 text-slate-300 rounded-xl font-medium transition-colors"
                title="重新读取服务端当前版本（放弃本表单草稿，If-Match 基线随之刷新）"
              >
                <RefreshCw className={`w-3.5 h-3.5 ${isReloading ? 'animate-spin' : ''}`} />
                <span>{isReloading ? '重新加载中...' : '重新加载服务端版本'}</span>
              </button>
            ) : (
              <span />
            )}
            <div className="flex items-center gap-3">
              <button
                type="button"
                onClick={onClose}
                className="px-4 py-2 bg-slate-800 hover:bg-slate-700 text-slate-300 rounded-xl font-medium transition-colors"
              >
                取消
              </button>
              <button
                type="submit"
                disabled={isSaving}
                className="flex items-center gap-2 px-5 py-2 bg-indigo-600 hover:bg-indigo-500 text-white rounded-xl font-medium transition-colors shadow-lg shadow-indigo-600/20 disabled:opacity-50"
              >
                <Save className="w-4 h-4" />
                <span>{isSaving ? '保存中...' : '保存门户设置'}</span>
              </button>
            </div>
          </div>

        </form>

      </div>
    </div>
  );
};
