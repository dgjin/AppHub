import React from 'react';
import { 
  Terminal, 
  Sparkles, 
  RefreshCw, 
  LayoutGrid, 
  List, 
  FolderGit2,
  Globe,
  Boxes,
  Rocket,
  Radar,
  User,
  LogOut
} from 'lucide-react';
import type { UserSummary } from '../api/types';

export type MainViewTab = 'portal' | 'projects' | 'deployments';

interface NavbarProps {
  user: UserSummary | null;
  onLogout: () => void;
  onRefresh: () => void;
  onOpenScan: () => void;
  onToggleTerminal: () => void;
  onToggleAi: () => void;
  viewMode: 'grid' | 'table';
  setViewMode: (mode: 'grid' | 'table') => void;
  mainView: MainViewTab;
  setMainView: (view: MainViewTab) => void;
  isLoading: boolean;
}

export const Navbar: React.FC<NavbarProps> = ({
  user,
  onLogout,
  onRefresh,
  onOpenScan,
  onToggleTerminal,
  onToggleAi,
  viewMode,
  setViewMode,
  mainView,
  setMainView,
  isLoading
}) => {
  return (
    <header className="sticky top-0 z-30 bg-slate-900/95 backdrop-blur-md border-b border-slate-800/90 px-4 py-2.5">
      <div className="max-w-7xl mx-auto flex flex-col lg:flex-row items-center justify-between gap-3">
        
        {/* Brand & Session Info */}
        <div className="flex items-center gap-3 w-full lg:w-auto justify-between lg:justify-start">
          <div className="flex items-center gap-2.5">
            <div className="p-2 bg-gradient-to-br from-indigo-500 to-purple-600 rounded-xl shadow-lg shadow-indigo-500/20 text-white font-bold flex items-center justify-center">
              <FolderGit2 className="w-5 h-5" />
            </div>
            <div>
              <div className="flex items-center gap-2">
                <h1 className="text-lg font-bold text-white tracking-tight">AppHub</h1>
                <span className="px-1.5 py-0.5 text-[10px] font-semibold tracking-wide uppercase bg-indigo-500/10 text-indigo-400 border border-indigo-500/30 rounded-md">
                  v2.0 门户版
                </span>
              </div>
              <p className="text-[11px] text-slate-400 font-mono hidden sm:block">
                应用管理 &bull; 部署发布 &bull; 统一门户
              </p>
            </div>
          </div>

          {/* Session Badge (server-side session, no client-selected directory) */}
          <div
            className="flex items-center gap-2 px-2.5 py-1.5 bg-slate-800/80 border border-slate-700/70 rounded-lg text-xs font-mono text-slate-300"
            title="当前登录的本地账户（会话存储在服务端）"
          >
            <User className="w-3.5 h-3.5 text-indigo-400" />
            <span className="max-w-[150px] sm:max-w-[220px] truncate">
              {user ? user.displayName || user.username : '未登录'}
            </span>
            {user && (
              <span className="text-[10px] bg-slate-700 text-slate-300 px-1.5 py-0.2 rounded font-sans">
                {user.globalRole}
              </span>
            )}
          </div>
        </div>

        {/* Central Main Navigation: Portal, Projects, Deployments */}
        <nav className="flex items-center p-1 bg-slate-950/80 border border-slate-800 rounded-2xl gap-1">
          <button
            onClick={() => setMainView('portal')}
            className={`flex items-center gap-1.5 px-4 py-1.5 rounded-xl text-xs font-semibold transition-all ${
              mainView === 'portal'
                ? 'bg-gradient-to-r from-indigo-600 to-purple-600 text-white shadow-md shadow-indigo-500/20'
                : 'text-slate-400 hover:text-white hover:bg-slate-850'
            }`}
          >
            <Globe className="w-3.5 h-3.5" />
            <span>应用门户</span>
          </button>

          <button
            onClick={() => setMainView('projects')}
            className={`flex items-center gap-1.5 px-4 py-1.5 rounded-xl text-xs font-semibold transition-all ${
              mainView === 'projects'
                ? 'bg-gradient-to-r from-indigo-600 to-purple-600 text-white shadow-md shadow-indigo-500/20'
                : 'text-slate-400 hover:text-white hover:bg-slate-850'
            }`}
          >
            <Boxes className="w-3.5 h-3.5" />
            <span>应用管理</span>
          </button>

          <button
            onClick={() => setMainView('deployments')}
            className={`flex items-center gap-1.5 px-4 py-1.5 rounded-xl text-xs font-semibold transition-all ${
              mainView === 'deployments'
                ? 'bg-gradient-to-r from-indigo-600 to-purple-600 text-white shadow-md shadow-indigo-500/20'
                : 'text-slate-400 hover:text-white hover:bg-slate-850'
            }`}
          >
            <Rocket className="w-3.5 h-3.5" />
            <span>部署管理</span>
          </button>
        </nav>

        {/* Global Toolbar Controls */}
        <div className="flex items-center gap-2 w-full lg:w-auto justify-end overflow-x-auto pb-1 lg:pb-0">
          
          {/* Sign out (server-side session revocation) */}
          <button
            onClick={onLogout}
            className="flex items-center gap-1.5 px-2.5 py-1.5 bg-slate-800/80 hover:bg-slate-700 text-slate-200 border border-slate-700 rounded-lg text-xs font-medium transition-all shrink-0"
            title="退出登录（注销服务端会话）"
          >
            <LogOut className="w-3.5 h-3.5 text-rose-400" />
            <span className="whitespace-nowrap hidden sm:inline">退出</span>
          </button>

          {/* Refresh project list (re-reads /api/v1/projects) */}
          <button
            onClick={onRefresh}
            disabled={isLoading}
            className="p-1.5 bg-slate-800 hover:bg-slate-700 text-slate-200 border border-slate-700 rounded-lg text-xs transition-all shrink-0"
            title="刷新项目列表（重新拉取 /api/v1/projects）"
          >
            <RefreshCw className={`w-4 h-4 text-slate-300 ${isLoading ? 'animate-spin' : ''}`} />
          </button>

          {/* Root scan (ADMIN surface; the modal states 403 truthfully) */}
          <button
            onClick={onOpenScan}
            className="flex items-center gap-1.5 px-2.5 py-1.5 bg-slate-800 hover:bg-slate-700 text-slate-200 border border-slate-700 rounded-lg text-xs font-medium transition-all hover:border-slate-500 shrink-0"
            title="根目录扫描（注册根 / 触发扫描，ADMIN 权限）"
          >
            <Radar className="w-3.5 h-3.5 text-cyan-400" />
            <span className="hidden sm:inline">扫描</span>
          </button>

          {/* View Mode Toggle (Only in projects view) */}
          {mainView === 'projects' && (
            <div className="flex items-center bg-slate-800/90 border border-slate-700/80 rounded-lg p-0.5 shrink-0">
              <button
                onClick={() => setViewMode('grid')}
                className={`p-1.5 rounded-md text-xs transition-all ${
                  viewMode === 'grid'
                    ? 'bg-indigo-600 text-white shadow-sm'
                    : 'text-slate-400 hover:text-slate-200'
                }`}
                title="网格视图"
              >
                <LayoutGrid className="w-3.5 h-3.5" />
              </button>
              <button
                onClick={() => setViewMode('table')}
                className={`p-1.5 rounded-md text-xs transition-all ${
                  viewMode === 'table'
                    ? 'bg-indigo-600 text-white shadow-sm'
                    : 'text-slate-400 hover:text-slate-200'
                }`}
                title="表格视图"
              >
                <List className="w-3.5 h-3.5" />
              </button>
            </div>
          )}

          {/* Terminal Drawer Button */}
          <button
            onClick={onToggleTerminal}
            className="flex items-center gap-1.5 px-2.5 py-1.5 bg-slate-800 hover:bg-slate-700 text-slate-200 border border-slate-700 rounded-lg text-xs font-medium transition-all hover:border-slate-500 shrink-0"
          >
            <Terminal className="w-3.5 h-3.5 text-amber-400" />
            <span className="hidden sm:inline">终端</span>
          </button>

          {/* Gemini AI Assistant */}
          <button
            onClick={onToggleAi}
            className="flex items-center gap-1.5 px-3 py-1.5 bg-gradient-to-r from-purple-600 to-indigo-600 hover:from-purple-500 hover:to-indigo-500 text-white rounded-lg text-xs font-medium shadow-md shadow-purple-500/20 transition-all shrink-0"
          >
            <Sparkles className="w-3.5 h-3.5 text-purple-200" />
            <span>AI 助手</span>
          </button>
        </div>

      </div>
    </header>
  );
};
