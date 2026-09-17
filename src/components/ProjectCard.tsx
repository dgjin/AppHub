import React from 'react';
import { 
  Play, 
  Square, 
  Star, 
  Terminal, 
  FileText, 
  ExternalLink, 
  GitBranch, 
  Folder, 
  Code, 
  MoreVertical,
  Activity,
  Layers,
  Container,
  PackageX
} from 'lucide-react';
import { Project } from '../types';
import { getEcosystemColor } from '../utils';

interface ProjectCardProps {
  project: Project;
  onRunScript: (project: Project, scriptId: string) => void;
  onStopProcess: (project: Project) => void;
  onInspectProject: (project: Project, defaultTab?: 'overview' | 'scripts' | 'env' | 'logs') => void;
  onToggleFavorite: (project: Project) => void;
  onOpenTerminal: (project: Project) => void;
  onCleanCache?: (project: Project) => void;
}

export const ProjectCard: React.FC<ProjectCardProps> = ({
  project,
  onRunScript,
  onStopProcess,
  onInspectProject,
  onToggleFavorite,
  onOpenTerminal,
  onCleanCache
}) => {
  const isRunning = project.process.status === 'running';
  const ecoColor = getEcosystemColor(project.ecosystem);

  // Default primary script (e.g. dev or start or main)
  const primaryScript = project.scripts.find(s => 
    s.name === 'dev' || s.name === 'start' || s.name === 'main.py' || s.name === 'go run' || s.name === 'cargo run' || s.name === 'compose up'
  ) || project.scripts[0];

  return (
    <div className={`group bg-slate-900/90 border rounded-xl p-4 transition-all duration-200 hover:shadow-xl hover:shadow-slate-950/50 flex flex-col justify-between relative overflow-hidden ${
      isRunning ? 'border-emerald-500/50 shadow-lg shadow-emerald-950/20' : 'border-slate-800 hover:border-slate-700'
    }`}>
      
      {/* Top Bar: Ecosystem & Favorite */}
      <div>
        <div className="flex items-center justify-between gap-2 mb-2.5">
          <div className="flex items-center gap-2">
            {/* Ecosystem Badge */}
            <span className={`px-2.5 py-1 rounded-md text-xs font-semibold uppercase tracking-wider border ${ecoColor.badge}`}>
              {project.ecosystem}
            </span>
            {project.framework && (
              <span className="px-2 py-0.5 rounded text-[11px] font-mono bg-slate-800 text-slate-300 border border-slate-700">
                {project.framework}
              </span>
            )}
          </div>

          <div className="flex items-center gap-1">
            {/* Favorite Star */}
            <button
              onClick={() => onToggleFavorite(project)}
              className={`p-1.5 rounded-lg transition-colors ${
                project.isFavorite 
                  ? 'text-amber-400 bg-amber-400/10' 
                  : 'text-slate-500 hover:text-slate-300 hover:bg-slate-800'
              }`}
              title={project.isFavorite ? '取消收藏' : '添加至收藏'}
            >
              <Star className="w-4 h-4 fill-current" />
            </button>
          </div>
        </div>

        {/* Title & Path */}
        <div className="mb-3">
          <div className="flex items-center justify-between gap-2">
            <h3 
              onClick={() => onInspectProject(project, 'overview')}
              className="text-base font-bold text-white group-hover:text-indigo-400 transition-colors cursor-pointer truncate"
              title={project.name}
            >
              {project.name}
            </h3>
            {project.version && (
              <span className="text-[11px] font-mono text-slate-500">v{project.version}</span>
            )}
          </div>
          <div className="flex items-center gap-1.5 mt-1 text-xs text-slate-400 font-mono">
            <Folder className="w-3.5 h-3.5 text-slate-500 shrink-0" />
            <span className="truncate" title={project.path}>{project.path}</span>
          </div>
        </div>

        {/* Description */}
        <p className="text-xs text-slate-400 line-clamp-2 mb-3 min-h-[32px]">
          {project.description}
        </p>

        {/* Tags & Git Branch */}
        <div className="flex flex-wrap items-center gap-1.5 mb-3">
          {project.gitBranch && (
            <span className="inline-flex items-center gap-1 px-2 py-0.5 rounded text-[11px] font-mono bg-indigo-950/60 text-indigo-300 border border-indigo-800/50">
              <GitBranch className="w-3 h-3 text-indigo-400" />
              {project.gitBranch}
            </span>
          )}
          {project.tags.map((tag, idx) => (
            <span key={idx} className="px-2 py-0.5 rounded text-[10px] font-medium bg-slate-800/80 text-slate-400 border border-slate-700/60">
              #{tag}
            </span>
          ))}
        </div>
      </div>

      {/* Middle Status Box when Running */}
      {isRunning ? (
        <div className="mb-3 p-2.5 bg-emerald-950/30 border border-emerald-500/30 rounded-lg flex items-center justify-between text-xs font-mono">
          <div className="flex items-center gap-2">
            <span className="relative flex h-2.5 w-2.5">
              <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-emerald-400 opacity-75"></span>
              <span className="relative inline-flex rounded-full h-2.5 w-2.5 bg-emerald-500"></span>
            </span>
            <span className="text-emerald-300 font-semibold">运行中</span>
            {project.port && (
              <span className="bg-emerald-900/60 text-emerald-200 px-1.5 py-0.2 rounded text-[11px]">
                :{project.port}
              </span>
            )}
          </div>
          <button
            onClick={() => onInspectProject(project, 'logs')}
            className="text-[11px] text-emerald-400 hover:underline flex items-center gap-1"
          >
            <Activity className="w-3 h-3" /> 日志
          </button>
        </div>
      ) : (
        /* Quick Script Selector Pills when Idle */
        <div className="mb-3 flex flex-wrap gap-1">
          {project.scripts.slice(0, 3).map((script) => (
            <button
              key={script.id}
              onClick={() => onRunScript(project, script.id)}
              className="px-2 py-1 bg-slate-800/90 hover:bg-slate-700 text-slate-300 hover:text-white rounded text-[11px] font-mono border border-slate-700/60 transition-colors flex items-center gap-1"
              title={`提交受控任务: ${script.command}`}
            >
              <Play className="w-2.5 h-2.5 text-indigo-400" />
              <span>{script.name}</span>
            </button>
          ))}
          {project.scripts.length > 3 && (
            <span className="px-1.5 py-0.5 text-[10px] text-slate-500 font-mono">
              +{project.scripts.length - 3} 个更多
            </span>
          )}
        </div>
      )}

      {/* Footer Controls: Primary Action & Secondary Actions */}
      <div className="pt-2 border-t border-slate-800/80 flex items-center justify-between gap-2">
        
        {/* Primary Start/Stop Execution Button */}
        {isRunning ? (
          <button
            onClick={() => onStopProcess(project)}
            className="flex-1 flex items-center justify-center gap-1.5 px-3 py-2 bg-red-600/90 hover:bg-red-500 text-white rounded-lg text-xs font-semibold shadow-sm transition-all"
          >
            <Square className="w-3.5 h-3.5 fill-current" />
            <span>停止进程</span>
          </button>
        ) : (
          <button
            onClick={() => primaryScript && onRunScript(project, primaryScript.id)}
            className="flex-1 flex items-center justify-center gap-1.5 px-3 py-2 bg-indigo-600 hover:bg-indigo-500 text-white rounded-lg text-xs font-semibold shadow-sm shadow-indigo-600/20 transition-all hover:scale-[1.02]"
          >
            <Play className="w-3.5 h-3.5 fill-current" />
            <span>启动 {primaryScript?.name || '项目'}</span>
          </button>
        )}

        {/* Secondary Action Toolbar */}
        <div className="flex items-center gap-1">
          {onCleanCache && (
            <button
              onClick={() => onCleanCache(project)}
              className="p-2 bg-slate-800 hover:bg-red-500/20 text-slate-400 hover:text-red-300 border border-slate-700/60 hover:border-red-500/30 rounded-lg text-xs transition-colors"
              title="清理缓存 / node_modules（释放系统空间）"
            >
              <PackageX className="w-4 h-4" />
            </button>
          )}
          <button
            onClick={() => onInspectProject(project, 'overview')}
            className="p-2 bg-slate-800 hover:bg-slate-700 text-slate-300 hover:text-white rounded-lg text-xs transition-colors"
            title="查看 README 与配置"
          >
            <FileText className="w-4 h-4" />
          </button>
          <button
            onClick={() => onOpenTerminal(project)}
            className="p-2 bg-slate-800 hover:bg-slate-700 text-slate-300 hover:text-white rounded-lg text-xs transition-colors"
            title="打开当前目录终端"
          >
            <Terminal className="w-4 h-4 text-amber-400" />
          </button>
        </div>

      </div>

    </div>
  );
};
