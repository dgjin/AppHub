import React from 'react';
import { 
  Activity, 
  Server, 
  Power, 
  AlertTriangle, 
  PackageX,
  Info
} from 'lucide-react';
import { Project } from '../types';

interface SystemResourceWidgetProps {
  projects: Project[];
  onStopProcess?: (project: Project) => void;
  onOpenDetail?: (project: Project, tab?: string) => void;
  onNavigateToProjects?: () => void;
  onCleanCache?: (project: Project) => void;
}

/**
 * Observed running instances and cache actions.
 *
 * Host CPU / memory telemetry used to come from the legacy Express endpoint and
 * is not provided by the /api/v1 backend yet (no GET /system/info), so this
 * widget shows an explicit unavailable notice instead of fabricated curves.
 */
export const SystemResourceWidget: React.FC<SystemResourceWidgetProps> = ({
  projects,
  onStopProcess,
  onOpenDetail,
  onNavigateToProjects,
  onCleanCache
}) => {
  // Only instances actually observed as RUNNING by the backend
  const runningProjects = projects.filter(p => p.process?.status === 'running');

  return (
    <div className="bg-slate-900/80 border border-slate-800 rounded-3xl p-5 sm:p-6 backdrop-blur-md shadow-xl transition-all">
      
      {/* Header Bar */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 pb-4 border-b border-slate-800/80">
        <div className="flex items-center gap-3">
          <div className="p-2.5 rounded-2xl border bg-cyan-500/10 text-cyan-400 border-cyan-500/20">
            <Activity className="w-5 h-5" />
          </div>
          <div>
            <div className="flex items-center gap-2">
              <h3 className="text-base sm:text-lg font-bold text-white tracking-tight">
                运行实例与资源概览
              </h3>
              <span className="px-2 py-0.5 text-[10px] font-mono rounded-full border bg-emerald-500/10 text-emerald-300 border-emerald-500/30">
                {runningProjects.length > 0 ? `${runningProjects.length} 个运行中` : '无运行实例'}
              </span>
            </div>
            <p className="text-xs text-slate-400 mt-0.5">
              运行状态来自后端实例观测；宿主 CPU / 内存指标当前不可用（后端未提供 GET /system/info）
            </p>
          </div>
        </div>

        <div className="flex items-center gap-2 shrink-0 self-end sm:self-auto">
          {onCleanCache && projects.length > 0 && (
            <button
              type="button"
              onClick={() => onCleanCache(projects[0])}
              className="flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-slate-800/70 hover:bg-amber-500/20 text-xs text-slate-300 hover:text-amber-300 border border-slate-700/60 hover:border-amber-500/30 transition-colors"
              title="冻结待清理缓存清单（node_modules 等允许目标）"
            >
              <PackageX className="w-3.5 h-3.5 text-amber-400" />
              <span>清理项目缓存</span>
            </button>
          )}
          {onNavigateToProjects && (
            <button
              type="button"
              onClick={onNavigateToProjects}
              className="text-xs font-mono text-indigo-400 hover:text-indigo-300 hover:underline shrink-0"
            >
              前往项目管理 →
            </button>
          )}
        </div>
      </div>

      {/* Host metrics unavailable notice */}
      <div className="mt-4 p-3 bg-slate-950/60 border border-slate-800/80 rounded-2xl flex items-start gap-2.5 text-xs text-slate-400">
        <Info className="w-4 h-4 text-indigo-400 shrink-0 mt-0.5" />
        <span>
          宿主资源趋势图已移除：旧版数据来自未鉴权的 Express 接口，而 <code className="font-mono text-indigo-300">/api/v1</code> 契约中的系统信息接口尚未实现，
          界面不再展示任何推测性数据。
        </span>
      </div>

      {/* Observed running instances */}
      <div className="mt-5 space-y-3">
        <div className="flex items-center justify-between text-xs font-mono text-slate-400">
          <span className="flex items-center gap-1.5">
            <Server className="w-3.5 h-3.5 text-emerald-400" />
            运行中的实例（观测值）
          </span>
          <span>停止接口尚未实现，操作会得到明确说明</span>
        </div>

        {runningProjects.length === 0 ? (
          <div className="bg-slate-950/50 border border-slate-800/80 rounded-2xl p-5 text-center">
            <Power className="w-6 h-6 text-slate-600 mx-auto mb-2" />
            <p className="text-xs text-slate-400">当前没有观测到运行中的实例。</p>
          </div>
        ) : (
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-2">
            {runningProjects.map(proj => {
              const port = proj.port || proj.process.port;

              return (
                <div 
                  key={proj.id}
                  className="bg-slate-900/90 border border-slate-800 rounded-xl p-2.5 flex items-center justify-between gap-2 text-xs hover:border-slate-700 transition-colors"
                >
                  <div className="min-w-0 flex-1">
                    <button
                      type="button"
                      onClick={() => onOpenDetail && onOpenDetail(proj, 'overview')}
                      className="font-semibold text-white truncate text-xs flex items-center gap-1.5 hover:text-indigo-300 transition-colors"
                      title="查看项目详情"
                    >
                      <span className="w-1.5 h-1.5 rounded-full bg-emerald-400 animate-pulse shrink-0"></span>
                      <span className="truncate">{proj.name}</span>
                    </button>
                    <div className="text-[10px] text-slate-400 font-mono mt-0.5 flex items-center gap-2">
                      {port && <span className="text-cyan-400 font-medium">:{port}</span>}
                      {proj.process.startedAt && <span>始于 {proj.process.startedAt}</span>}
                    </div>
                  </div>

                  <div className="flex items-center gap-1 shrink-0">
                    {onCleanCache && (
                      <button
                        type="button"
                        onClick={() => onCleanCache(proj)}
                        title="冻结待清理缓存清单"
                        className="p-1.5 rounded-lg bg-slate-800 hover:bg-amber-500/20 text-slate-400 hover:text-amber-300 border border-slate-700 transition-colors"
                      >
                        <PackageX className="w-3.5 h-3.5 text-amber-400" />
                      </button>
                    )}

                    {onStopProcess && (
                      <button
                        type="button"
                        onClick={() => onStopProcess(proj)}
                        title="停止接口（POST /instances/{id}/stop）尚未实现"
                        className="px-2.5 py-1.5 rounded-lg bg-red-500/10 hover:bg-red-500/20 text-red-300 hover:text-red-200 border border-red-500/20 text-[11px] font-medium transition-colors flex items-center gap-1 shrink-0"
                      >
                        <Power className="w-3 h-3 text-red-400" />
                        <span>停止</span>
                      </button>
                    )}
                  </div>
                </div>
              );
            })}
          </div>
        )}

        {runningProjects.length > 0 && (
          <div className="p-3 bg-amber-950/20 border border-amber-500/20 rounded-2xl flex items-start gap-2 text-[11px] text-amber-200/90">
            <AlertTriangle className="w-3.5 h-3.5 text-amber-400 shrink-0 mt-0.5" />
            <span>实例由部署/服务任务拉起；在停止接口落地前，请通过部署管理重新发布或使用受控命令处理。</span>
          </div>
        )}
      </div>

    </div>
  );
};
