import React from 'react';
import { 
  FolderGit2, 
  Activity, 
  Radio, 
  Star,
  CheckCircle2
} from 'lucide-react';
import { Project } from '../types';

interface StatsOverviewProps {
  projects: Project[];
}

export const StatsOverview: React.FC<StatsOverviewProps> = ({ projects }) => {
  const totalProjects = projects.length;
  const runningProjects = projects.filter(p => p.process.status === 'running').length;
  const favoriteProjects = projects.filter(p => p.isFavorite).length;

  // Active ports observed from running instances
  const activePorts = projects
    .map(p => p.port)
    .filter((port): port is number => Boolean(port));

  return (
    <div className="grid grid-cols-2 md:grid-cols-4 gap-3.5 mb-6">
      
      {/* Total Authorized Projects */}
      <div className="bg-slate-900/80 border border-slate-800 rounded-xl p-4 shadow-sm hover:border-slate-700 transition-all">
        <div className="flex items-center justify-between mb-2">
          <span className="text-xs font-medium text-slate-400">可见项目</span>
          <div className="p-2 bg-indigo-500/10 rounded-lg text-indigo-400">
            <FolderGit2 className="w-4 h-4" />
          </div>
        </div>
        <div className="flex items-baseline gap-2">
          <span className="text-2xl font-bold text-white tracking-tight">{totalProjects}</span>
          <span className="text-xs text-slate-400">个已授权项目</span>
        </div>
        <div className="mt-2 flex items-center gap-1.5 text-[11px] text-slate-400 font-mono">
          <CheckCircle2 className="w-3 h-3 text-emerald-400" />
          <span>来源：已注册根目录</span>
        </div>
      </div>

      {/* Active Running Processes */}
      <div className="bg-slate-900/80 border border-slate-800 rounded-xl p-4 shadow-sm hover:border-slate-700 transition-all">
        <div className="flex items-center justify-between mb-2">
          <span className="text-xs font-medium text-slate-400">运行中实例</span>
          <div className="p-2 bg-emerald-500/10 rounded-lg text-emerald-400">
            <Activity className="w-4 h-4" />
          </div>
        </div>
        <div className="flex items-baseline gap-2">
          <span className="text-2xl font-bold text-emerald-400 tracking-tight">{runningProjects}</span>
          <span className="text-xs text-slate-400">个活跃实例</span>
        </div>
        <div className="mt-2 flex items-center gap-1 text-[11px] text-emerald-400/90 font-mono">
          <span className="inline-block w-2 h-2 rounded-full bg-emerald-400 animate-pulse"></span>
          <span>来自实例观测</span>
        </div>
      </div>

      {/* Allocated Local Ports */}
      <div className="bg-slate-900/80 border border-slate-800 rounded-xl p-4 shadow-sm hover:border-slate-700 transition-all">
        <div className="flex items-center justify-between mb-2">
          <span className="text-xs font-medium text-slate-400">占用本地端口</span>
          <div className="p-2 bg-amber-500/10 rounded-lg text-amber-400">
            <Radio className="w-4 h-4" />
          </div>
        </div>
        <div className="flex items-baseline gap-2">
          <span className="text-2xl font-bold text-amber-300 tracking-tight">
            {activePorts.length > 0 ? activePorts.length : '0'}
          </span>
          <span className="text-xs text-slate-400">个分配端口</span>
        </div>
        <div className="mt-2 text-[11px] font-mono text-slate-400 truncate">
          {activePorts.length > 0 ? activePorts.map(p => `:${p}`).join(', ') : '暂无运行端口'}
        </div>
      </div>

      {/* Favorites */}
      <div className="bg-slate-900/80 border border-slate-800 rounded-xl p-4 shadow-sm hover:border-slate-700 transition-all">
        <div className="flex items-center justify-between mb-2">
          <span className="text-xs font-medium text-slate-400">已收藏项目</span>
          <div className="p-2 bg-purple-500/10 rounded-lg text-purple-400">
            <Star className="w-4 h-4" />
          </div>
        </div>
        <div className="flex items-baseline gap-2">
          <span className="text-2xl font-bold text-purple-300 tracking-tight">{favoriteProjects}</span>
          <span className="text-xs text-slate-400">个常用项目</span>
        </div>
        <div className="mt-2 text-[11px] font-mono text-slate-400 truncate">
          星标由服务端按账户保存
        </div>
      </div>

    </div>
  );
};
