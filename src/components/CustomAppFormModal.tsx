/**
 * Register/edit one hand-registered portal app (ADMIN).
 *
 * The three icon states mirror the contract: AUTO lets the client read the
 * app's own favicon, URL uses a registered link, and UPLOAD replaces the icon
 * with the picked image bytes after the record write is accepted. UPLOAD can
 * never be declared in a body - an edit that keeps the current upload simply
 * omits the icon fields, and an explicit AUTO/URL switch clears the upload.
 */

import React, { useEffect, useState } from 'react';
import {
  X,
  Save,
  PlusCircle,
  Pencil,
  Sparkles,
  Link2,
  Upload,
  Trash2,
  ShieldAlert,
  Image as ImageIcon,
} from 'lucide-react';
import type { CustomApp } from '../api/types';
import { ICON_MAX_BYTES, iconUploadContentType } from '../api/endpoints';
import { API_BASE } from '../api/client';

export type CustomAppIconMode = 'AUTO' | 'URL' | 'UPLOAD';

export interface CustomAppFormValues {
  name: string;
  description: string;
  url: string;
  category: string;
  iconMode: CustomAppIconMode;
  iconUrl: string;
}

interface CustomAppFormModalProps {
  isOpen: boolean;
  onClose: () => void;
  /** null → register a new app; otherwise edit this entry exactly as it was read. */
  app: CustomApp | null;
  /** Resolves to null on acceptance, otherwise the failure text shown inline. */
  onSubmit: (values: CustomAppFormValues, iconFile: File | null) => Promise<string | null>;
  /** Present in edit mode; resolves to null on acceptance. */
  onDelete?: (app: CustomApp) => Promise<string | null>;
}

const MODES: Array<{
  id: CustomAppIconMode;
  label: string;
  hint: string;
  icon: React.ReactNode;
}> = [
  {
    id: 'AUTO',
    label: '自动图标',
    hint: '由浏览器读取应用站点的 favicon；站点未提供时显示默认分类图标。',
    icon: <Sparkles className="w-4 h-4" />,
  },
  {
    id: 'URL',
    label: '图标链接',
    hint: '使用一个已发布的图片地址作为图标。',
    icon: <Link2 className="w-4 h-4" />,
  },
  {
    id: 'UPLOAD',
    label: '上传图片',
    hint: 'PNG / JPEG / WEBP / GIF / ICO，不超过 512 KiB。',
    icon: <Upload className="w-4 h-4" />,
  },
];

export const CustomAppFormModal: React.FC<CustomAppFormModalProps> = ({
  isOpen,
  onClose,
  app,
  onSubmit,
  onDelete,
}) => {
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [url, setUrl] = useState('');
  const [category, setCategory] = useState('');
  const [iconMode, setIconMode] = useState<CustomAppIconMode>('AUTO');
  const [iconUrl, setIconUrl] = useState('');
  const [iconFile, setIconFile] = useState<File | null>(null);
  const [isSaving, setIsSaving] = useState(false);
  const [isDeleting, setIsDeleting] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);

  const isEditing = app !== null;
  // Keep-the-upload is only legitimate while the stored state already is UPLOAD.
  const keepsCurrentUpload = isEditing && app.iconType === 'UPLOAD';

  useEffect(() => {
    if (!isOpen) return;
    setFormError(null);
    setConfirmDelete(false);
    setIconFile(null);
    if (app) {
      setName(app.name);
      setDescription(app.description);
      setUrl(app.url);
      setCategory(app.category ?? '');
      setIconMode(app.iconType);
      setIconUrl(app.iconUrl ?? '');
    } else {
      setName('');
      setDescription('');
      setUrl('');
      setCategory('');
      setIconMode('AUTO');
      setIconUrl('');
    }
  }, [isOpen, app]);

  if (!isOpen) return null;

  const pickFile = (file: File | null) => {
    setFormError(null);
    if (!file) {
      setIconFile(null);
      return;
    }
    if (iconUploadContentType(file) === null) {
      setIconFile(null);
      setFormError('图标仅支持 PNG、JPEG、WEBP、GIF 或 ICO 文件。');
      return;
    }
    if (file.size > ICON_MAX_BYTES) {
      setIconFile(null);
      setFormError('图标文件不得超过 512 KiB。');
      return;
    }
    setIconFile(file);
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!name.trim()) {
      setFormError('请填写应用名称。');
      return;
    }
    if (!description.trim()) {
      setFormError('请填写应用说明。');
      return;
    }
    if (!url.trim()) {
      setFormError('请填写访问地址（绝对 http/https 地址）。');
      return;
    }
    if (iconMode === 'URL' && !iconUrl.trim()) {
      setFormError('选择「图标链接」时必须填写图标地址。');
      return;
    }
    if (iconMode === 'UPLOAD' && !iconFile && !keepsCurrentUpload) {
      setFormError('请选择要上传的图标文件（PNG/JPEG/WEBP/GIF/ICO，≤512 KiB）。');
      return;
    }
    setIsSaving(true);
    setFormError(null);
    try {
      const failure = await onSubmit(
        {
          name: name.trim(),
          description: description.trim(),
          url: url.trim(),
          category: category.trim(),
          iconMode,
          iconUrl: iconUrl.trim(),
        },
        // A file picked before switching modes is not an upload request.
        iconMode === 'UPLOAD' ? iconFile : null,
      );
      if (failure) {
        // Refused (validation / stale version / network): draft and error stay.
        setFormError(failure);
        return;
      }
      onClose();
    } finally {
      setIsSaving(false);
    }
  };

  const handleDelete = async () => {
    if (!app || !onDelete) return;
    if (!confirmDelete) {
      setConfirmDelete(true);
      return;
    }
    setIsDeleting(true);
    setFormError(null);
    try {
      const failure = await onDelete(app);
      if (failure) {
        setFormError(failure);
        return;
      }
      onClose();
    } finally {
      setIsDeleting(false);
    }
  };

  const previewSrc =
    iconMode === 'URL' && iconUrl.trim()
      ? iconUrl.trim()
      : keepsCurrentUpload && app
        ? `${API_BASE}/portal/custom-apps/${app.id}/icon?v=${app.version}`
        : null;

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/75 backdrop-blur-sm animate-fadeIn">
      <div className="bg-slate-900 border border-slate-700/80 rounded-2xl w-full max-w-lg shadow-2xl overflow-hidden flex flex-col max-h-[92vh]">

        {/* Header */}
        <div className="px-5 py-4 border-b border-slate-800 flex items-center justify-between bg-slate-950/60">
          <div className="flex items-center gap-2.5">
            <div className="p-2 bg-indigo-500/10 border border-indigo-500/30 rounded-xl text-indigo-400">
              {isEditing ? <Pencil className="w-5 h-5" /> : <PlusCircle className="w-5 h-5" />}
            </div>
            <div>
              <h2 className="text-sm font-bold text-white">
                {isEditing ? '编辑门户应用' : '手工添加门户应用'}
              </h2>
              <p className="text-xs text-slate-400 font-mono">
                {app ? `#${app.id} · v${app.version}` : '登记一个已发布的访问入口'}
              </p>
            </div>
          </div>
          <button
            onClick={onClose}
            className="p-1.5 text-slate-400 hover:text-white hover:bg-slate-800 rounded-lg transition-colors"
            title="关闭"
          >
            <X className="w-5 h-5" />
          </button>
        </div>

        {/* Form */}
        <form onSubmit={handleSubmit} className="p-5 space-y-4 text-xs text-slate-300 overflow-y-auto">

          {formError && (
            <div className="flex items-start gap-2 p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
              <ShieldAlert className="w-3.5 h-3.5 shrink-0 mt-0.5" />
              <span>{formError}</span>
            </div>
          )}

          <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
            <div className="sm:col-span-2">
              <label className="block text-slate-400 mb-1 font-medium">应用名称</label>
              <input
                type="text"
                value={name}
                onChange={(e) => setName(e.target.value)}
                placeholder="例如: 订单中心控制台"
                maxLength={200}
                className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
                required
              />
            </div>
            <div>
              <label className="block text-slate-400 mb-1 font-medium">分类标签（可选）</label>
              <input
                type="text"
                value={category}
                onChange={(e) => setCategory(e.target.value)}
                placeholder="例如: Ops"
                maxLength={64}
                className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              />
            </div>
          </div>

          <div>
            <label className="block text-slate-400 mb-1 font-medium">应用说明</label>
            <textarea
              value={description}
              onChange={(e) => setDescription(e.target.value)}
              placeholder="简述该应用的用途、面向的使用者与主要内容..."
              rows={2}
              maxLength={4000}
              className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none resize-none"
              required
            />
          </div>

          <div>
            <label className="block text-slate-400 mb-1 font-medium">访问地址（绝对 http/https）</label>
            <input
              type="text"
              value={url}
              onChange={(e) => setUrl(e.target.value)}
              placeholder="https://orders.example.com/"
              className="w-full px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white font-mono placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              required
            />
            <p className="text-[11px] text-slate-500 mt-1">
              展示与跳转地址；服务端不会代理或探测其可达性（无内嵌凭据）。
            </p>
          </div>

          {/* Icon mode */}
          <div className="pt-1 border-t border-slate-800">
            <label className="block text-slate-400 mb-2 mt-3 font-medium">应用图标</label>
            <div className="grid grid-cols-3 gap-2">
              {MODES.map((mode) => (
                <button
                  key={mode.id}
                  type="button"
                  onClick={() => {
                    setIconMode(mode.id);
                    setFormError(null);
                  }}
                  className={`flex items-center justify-center gap-1.5 px-2 py-2 rounded-xl border text-[11px] font-medium transition-colors ${
                    iconMode === mode.id
                      ? 'bg-indigo-600/20 text-indigo-300 border-indigo-500/60'
                      : 'bg-slate-950 text-slate-400 border-slate-700 hover:text-white'
                  }`}
                >
                  {mode.icon}
                  <span>{mode.label}</span>
                </button>
              ))}
            </div>
            <p className="text-[11px] text-slate-500 mt-2">
              {MODES.find((m) => m.id === iconMode)?.hint}
            </p>

            {iconMode === 'URL' && (
              <input
                type="text"
                value={iconUrl}
                onChange={(e) => setIconUrl(e.target.value)}
                placeholder="https://cdn.example.com/icon.png"
                className="w-full mt-2 px-3 py-2 bg-slate-950 border border-slate-700 rounded-xl text-white font-mono placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
              />
            )}

            {iconMode === 'UPLOAD' && (
              <div className="mt-2 space-y-2">
                <input
                  type="file"
                  accept=".png,.jpg,.jpeg,.gif,.webp,.ico,image/png,image/jpeg,image/gif,image/webp,image/x-icon"
                  onChange={(e) => pickFile(e.target.files?.[0] ?? null)}
                  className="w-full text-[11px] text-slate-400 file:mr-3 file:px-3 file:py-1.5 file:rounded-lg file:border-0 file:bg-slate-800 file:text-slate-200 file:text-[11px] file:cursor-pointer hover:file:bg-slate-700"
                />
                {iconFile ? (
                  <p className="text-[11px] text-emerald-300 font-mono">
                    已选择 {iconFile.name}（{(iconFile.size / 1024).toFixed(1)} KiB），将在条目保存后上传。
                  </p>
                ) : keepsCurrentUpload ? (
                  <p className="text-[11px] text-slate-500">
                    未选择新文件：保留当前已上传的图标（上传状态不可在主体中声明）。
                  </p>
                ) : null}
              </div>
            )}

            {/* Current / intended icon preview */}
            <div className="mt-3 flex items-center gap-3 bg-slate-950/70 border border-slate-800 rounded-xl px-3 py-2.5">
              <div className="w-9 h-9 rounded-lg border border-slate-700 bg-slate-900 flex items-center justify-center overflow-hidden shrink-0">
                {previewSrc ? (
                  <img
                    src={previewSrc}
                    alt="图标预览"
                    className="w-full h-full object-contain"
                    onError={(e) => {
                      (e.currentTarget as HTMLImageElement).style.display = 'none';
                    }}
                  />
                ) : (
                  <ImageIcon className="w-4 h-4 text-slate-500" />
                )}
              </div>
              <span className="text-[11px] text-slate-500 leading-relaxed">
                {iconMode === 'AUTO'
                  ? 'AUTO：客户端尝试读取应用站点 favicon，服务端不保证存在。'
                  : iconMode === 'URL'
                    ? 'URL：门户将直接加载该图片地址。'
                    : 'UPLOAD：图标字节由受控端点保存并按 no-store 规则返回。'}
              </span>
            </div>
          </div>

          {/* Server-owned preconditions */}
          <p className="text-[11px] text-slate-500 leading-relaxed pt-2 border-t border-slate-800">
            登记与修改需要 ADMIN 权限；保存携带读取时的版本作为 If-Match（缺失前置条件 400、头部过期 412、
            主体版本不符 409）。所有登录用户均可读取并访问该门户条目。若保存被拒是因为版本已过期，
            请关闭后重新打开本表单以载入最新版本。
          </p>

          {/* Actions */}
          <div className="flex items-center justify-between gap-3 pt-3 border-t border-slate-800">
            {isEditing && onDelete ? (
              <button
                type="button"
                onClick={handleDelete}
                disabled={isSaving || isDeleting}
                className={`flex items-center gap-1.5 px-3 py-2 rounded-xl font-medium transition-colors disabled:opacity-50 ${
                  confirmDelete
                    ? 'bg-red-500/20 text-red-300 border border-red-500/50'
                    : 'bg-slate-800 hover:bg-slate-700 text-slate-300'
                }`}
                title="物理删除该门户条目并级联清理其访问与点赞明细"
              >
                <Trash2 className="w-3.5 h-3.5" />
                <span>{isDeleting ? '删除中...' : confirmDelete ? '确认删除' : '删除应用'}</span>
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
                disabled={isSaving || isDeleting}
                className="flex items-center gap-2 px-5 py-2 bg-indigo-600 hover:bg-indigo-500 text-white rounded-xl font-medium transition-colors shadow-lg shadow-indigo-600/20 disabled:opacity-50"
              >
                <Save className="w-4 h-4" />
                <span>{isSaving ? '保存中...' : isEditing ? '保存修改' : '登记应用'}</span>
              </button>
            </div>
          </div>

        </form>

      </div>
    </div>
  );
};
