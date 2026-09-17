import React from 'react';
import { 
  Play, 
  Square, 
  Star, 
  Terminal, 
  FileText, 
  GitBranch, 
  Folder,
  Activity,
  CheckCircle2,
  AlertCircle,
  PackageX
} from 'lucide-react';
import { Project } from '../types';
import { getEcosystemColor } from '../utils';

interface ProjectTableProps {
  projects: Project[];
  onRunScript: (project: Project, scriptId: string) => void;
  onStopProcess: (project: Project) => void;
  onInspectProject: (project: Project, defaultTab?: 'overview' | 'scripts' | 'env' | 'logs') => void;
  onToggleFavorite: (project: Project) => void;
  onOpenTerminal: (project: Project) => void;
  onCleanCache?: (project: Project) => void;
}

export const ProjectTable: React.FC<ProjectTableProps> = ({
  projects,
  onRunScript,
  onStopProcess,
  onInspectProject,
  onToggleFavorite,
  onOpenTerminal,
  onCleanCache
}) => {
  return (
    <div className="bg-slate-900/90 border border-slate-800 rounded-xl overflow-hidden shadow-lg">
      <div className="overflow-x-auto">
        <table className="w-full text-left text-xs">
          <thead className="bg-slate-950/80 text-slate-400 font-mono border-b border-slate-800 uppercase tracking-wider text-[11px]">
            <tr>
              <th className="py-3 px-4 w-10"></th>
              <th className="py-3 px-4">项目名称与路径</th>
              <th className="py-3 px-4">技术生态</th>
              <th className="py-3 px-4">Git 分支</th>
              <th className="py-3 px-4">运行状态与端口</th>
              <th className="py-3 px-4">常用脚本</th>
              <th className="py-3 px-4 text-right">快捷操作</th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-800/80">
            {projects.map((project) => {
              const isRunning = project.process.status === 'running';
              const ecoColor = getEcosystemColor(project.ecosystem);
              const primaryScript = project.scripts[0];

              return (
                <tr 
                  key={project.id}
                  className="hover:bg-slate-800/50 transition-colors group"
                >
                  {/* Star */}
                  <td className="py-3 px-4">
                    <button
                      onClick={() => onToggleFavorite(project)}
                      className={`p-1 rounded transition-colors ${
                        project.isFavorite 
                          ? 'text-amber-400' 
                          : 'text-slate-600 hover:text-slate-400'
                      }`}
                      title={project.isFavorite ? '取消收藏' : '添加收藏'}
                    >
                      <Star className="w-4 h-4 fill-current" />
                    </button>
                  </td>

                  {/* Name & Path */}
                  <td className="py-3 px-4">
                    <div 
                      onClick={() => onInspectProject(project, 'overview')}
                      className="cursor-pointer"
                    >
                      <div className="font-bold text-white group-hover:text-indigo-400 transition-colors flex items-center gap-2">
                        <span>{project.name}</span>
                        {project.version && (
                          <span className="text-[10px] text-slate-500 font-mono">v{project.version}</span>
                        )}
                      </div>
                      <div className="text-[11px] font-mono text-slate-500 flex items-center gap-1 mt-0.5">
                        <Folder className="w-3 h-3 text-slate-600" />
                        <span className="truncate max-w-xs">{project.path}</span>
                      </div>
                    </div>
                  </td>

                  {/* Ecosystem */}
                  <td className="py-3 px-4 whitespace-nowrap">
                    <div className="flex items-center gap-1.5">
                      <span className={`px-2 py-0.5 rounded text-[11px] font-semibold border ${ecoColor.badge}`}>
                        {project.ecosystem}
                      </span>
                      {project.framework && (
                        <span className="text-slate-400 text-[11px] font-mono">
                          {project.framework}
                        </span>
                      )}
                    </div>
                  </td>

                  {/* Git Branch */}
                  <td className="py-3 px-4 whitespace-nowrap">
                    {project.gitBranch ? (
                      <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded text-[11px] font-mono bg-indigo-950/60 text-indigo-300 border border-indigo-800/50">
                        <GitBranch className="w-3 h-3 text-indigo-400" />
                        {project.gitBranch}
                      </span>
                    ) : (
                      <span className="text-slate-600 text-[11px]">-</span>
                    )}
                  </td>

                  {/* Status & Port */}
                  <td className="py-3 px-4 whitespace-nowrap">
                    {isRunning ? (
                      <div className="inline-flex items-center gap-1.5 px-2.5 py-1 bg-emerald-950/60 text-emerald-300 border border-emerald-500/40 rounded-full font-mono text-[11px]">
                        <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse"></span>
                        <span>运行中</span>
                        {project.port && <span className="font-bold">:{project.port}</span>}
                      </div>
                    ) : (
                      <div className="inline-flex items-center gap-1 text-slate-500 font-mono text-[11px]">
                        <span className="w-2 h-2 rounded-full bg-slate-600"></span>
                        <span>未运行</span>
                      </div>
                    )}
                  </td>

                  {/* Quick Scripts */}
                  <td className="py-3 px-4">
                    <div className="flex items-center gap-1.5 overflow-x-auto max-w-xs">
                      {project.scripts.slice(0, 2).map((s) => (
                        <button
                          key={s.id}
                          onClick={() => onRunScript(project, s.id)}
                          className="px-2 py-0.5 bg-slate-800 hover:bg-slate-700 text-slate-300 rounded text-[11px] font-mono border border-slate-700 whitespace-nowrap flex items-center gap-1"
                        >
                          <Play className="w-2.5 h-2.5 text-indigo-400" />
                          <span>{s.name}</span>
                        </button>
                      ))}
                    </div>
                  </td>

                  {/* Actions */}
                  <td className="py-3 px-4 text-right whitespace-nowrap">
                    <div className="flex items-center justify-end gap-1.5">
                      {isRunning ? (
                        <button
                          onClick={() => onStopProcess(project)}
                          className="px-2.5 py-1 bg-red-600 hover:bg-red-500 text-white rounded text-xs font-medium flex items-center gap-1"
                        >
                          <Square className="w-3 h-3 fill-current" />
                          <span>停止</span>
                        </button>
                      ) : (
                        <button
                          onClick={() => primaryScript && onRunScript(project, primaryScript.id)}
                          className="px-2.5 py-1 bg-indigo-600 hover:bg-indigo-500 text-white rounded text-xs font-medium flex items-center gap-1"
                        >
                          <Play className="w-3 h-3 fill-current" />
                          <span>运行</span>
                        </button>
                      )}

                      {onCleanCache && (
                        <button
                          onClick={() => onCleanCache(project)}
                          className="p-1.5 bg-slate-800 hover:bg-red-500/20 text-slate-400 hover:text-red-300 border border-slate-700/60 hover:border-red-500/30 rounded"
                          title="清理缓存 / node_modules"
                        >
                          <PackageX className="w-3.5 h-3.5" />
                        </button>
                      )}

                      <button
                        onClick={() => onInspectProject(project, 'overview')}
                        className="p-1.5 bg-slate-800 hover:bg-slate-700 text-slate-300 rounded"
                        title="查看详情"
                      >
                        <FileText className="w-3.5 h-3.5" />
                      </button>

                      <button
                        onClick={() => onOpenTerminal(project)}
                        className="p-1.5 bg-slate-800 hover:bg-slate-700 text-amber-400 rounded"
                        title="打开终端"
                      >
                        <Terminal className="w-3.5 h-3.5" />
                      </button>
                    </div>
                  </td>

                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </div>
  );
};
