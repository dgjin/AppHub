/**
 * Server-backed quick-access panel ("frequent / recent").
 *
 * The counters come from GET /portal/interactions - real visit rows and real
 * like counters for the targets currently visible to the caller. The browser
 * keeps no second, locally invented copy, and the contract has no
 * clear-history endpoint, so there is deliberately no destructive action here.
 */

import React, { useState } from 'react';
import {
  Flame,
  Clock,
  ArrowUpRight,
  Compass,
  Zap,
  ThumbsUp,
} from 'lucide-react';
import type { Project } from '../types';
import type { CustomApp, PortalInteraction, TargetKind } from '../api/types';

interface AccessHistoryPanelProps {
  projects: Project[];
  customApps: CustomApp[];
  interactions: PortalInteraction[];
  onOpenApp: (project: Project) => void;
  onOpenCustomApp: (app: CustomApp) => void;
  getCategoryTheme: (category: string) => {
    badge: string;
    avatarBg: string;
    accentHover: string;
    enterBtn: string;
  };
  getCategoryIcon: (category: string) => React.ReactNode;
}

interface HistoryEntry {
  key: string;
  kind: TargetKind;
  title: string;
  category: string;
  isRunning: boolean;
  port?: number;
  version?: string;
  count: number;
  lastVisitedAt: number | null;
  likeCount: number;
  likedByMe: boolean;
  project?: Project;
  customApp?: CustomApp;
}

export const AccessHistoryPanel: React.FC<AccessHistoryPanelProps> = ({
  projects,
  customApps,
  interactions,
  onOpenApp,
  onOpenCustomApp,
  getCategoryTheme,
  getCategoryIcon,
}) => {
  const [filterMode, setFilterMode] = useState<'frequent' | 'recent'>('frequent');

  const projectMap = new Map<string, Project>();
  projects.forEach((p) => projectMap.set(p.id, p));
  const customAppMap = new Map<string, CustomApp>();
  customApps.forEach((a) => customAppMap.set(a.id, a));

  // Only targets with a real recorded visit by this user are listed; a target
  // that vanished between fetches is dropped instead of shown half-resolved.
  const entries: HistoryEntry[] = [];
  for (const row of interactions) {
    if (row.myVisitCount <= 0) continue;
    const lastVisitedAt = row.myLastVisitedAt ? Date.parse(row.myLastVisitedAt) : null;
    if (row.targetKind === 'PROJECT') {
      const project = projectMap.get(row.targetId);
      if (!project) continue;
      entries.push({
        key: `PROJECT:${row.targetId}`,
        kind: 'PROJECT',
        title: project.portalConfig?.portalTitle || project.name,
        category: project.portalConfig?.category || 'other',
        isRunning: project.process.status === 'running',
        port: project.port || project.process.port,
        version: project.version,
        count: row.myVisitCount,
        lastVisitedAt,
        likeCount: row.likeCount,
        likedByMe: row.likedByMe,
        project,
      });
    } else {
      const customApp = customAppMap.get(row.targetId);
      if (!customApp) continue;
      entries.push({
        key: `CUSTOM_APP:${row.targetId}`,
        kind: 'CUSTOM_APP',
        title: customApp.name,
        category: customApp.category || 'other',
        isRunning: true,
        count: row.myVisitCount,
        lastVisitedAt,
        likeCount: row.likeCount,
        likedByMe: row.likedByMe,
        customApp,
      });
    }
  }

  const lastVisitedValue = (entry: HistoryEntry) => entry.lastVisitedAt ?? -1;
  const sortedItems = [...entries]
    .sort((a, b) => {
      if (filterMode === 'frequent') {
        if (b.count !== a.count) return b.count - a.count;
        return lastVisitedValue(b) - lastVisitedValue(a);
      }
      return lastVisitedValue(b) - lastVisitedValue(a);
    })
    .slice(0, 6);

  const formatTimeAgo = (timestamp: number | null) => {
    if (timestamp === null) return '时间未知';
    const diff = Math.max(0, Date.now() - timestamp);
    const minutes = Math.floor(diff / (1000 * 60));
    const hours = Math.floor(diff / (1000 * 60 * 60));
    const days = Math.floor(diff / (1000 * 60 * 60 * 24));

    if (minutes < 1) return '刚刚';
    if (minutes < 60) return `${minutes}分钟前`;
    if (hours < 24) return `${hours}小时前`;
    return `${days}天前`;
  };

  const totalAccesses = entries.reduce((acc, curr) => acc + curr.count, 0);

  // Recommendations for the empty state: hand-registered apps first, then projects.
  const suggestions: HistoryEntry[] = [
    ...customApps.map((app) => ({
      key: `CUSTOM_APP:${app.id}`,
      kind: 'CUSTOM_APP' as TargetKind,
      title: app.name,
      category: app.category || 'other',
      isRunning: true,
      count: 0,
      lastVisitedAt: null,
      likeCount: 0,
      likedByMe: false,
      customApp: app,
    })),
    ...projects.map((project) => ({
      key: `PROJECT:${project.id}`,
      kind: 'PROJECT' as TargetKind,
      title: project.portalConfig?.portalTitle || project.name,
      category: project.portalConfig?.category || 'other',
      isRunning: project.process.status === 'running',
      count: 0,
      lastVisitedAt: null,
      likeCount: 0,
      likedByMe: false,
      project,
    })),
  ].slice(0, 3);

  const openEntry = (entry: HistoryEntry) => {
    if (entry.kind === 'PROJECT' && entry.project) {
      onOpenApp(entry.project);
    } else if (entry.customApp) {
      onOpenCustomApp(entry.customApp);
    }
  };

  return (
    <div className="bg-slate-900/80 border border-slate-800 rounded-3xl p-5 sm:p-6 backdrop-blur-md shadow-xl transition-all relative overflow-hidden">

      {/* Header bar */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pb-4 border-b border-slate-800/80">

        <div className="flex items-center gap-3">
          <div className="p-2.5 rounded-2xl bg-gradient-to-br from-amber-500/10 to-orange-500/10 border border-amber-500/20 text-amber-400">
            <Flame className="w-5 h-5" />
          </div>
          <div>
            <div className="flex items-center gap-2">
              <h3 className="text-base sm:text-lg font-bold text-white tracking-tight">
                常用工作流与访问记录
              </h3>
              {totalAccesses > 0 && (
                <span className="px-2 py-0.5 text-[10px] font-mono rounded-full bg-amber-500/10 text-amber-300 border border-amber-500/30">
                  累计 {totalAccesses} 次使用
                </span>
              )}
            </div>
            <p className="text-xs text-slate-400 mt-0.5">
              由服务端记录的真实访问与点赞数据汇总，点击卡片即可快速直达（持久化保存，无本地伪造计数）
            </p>
          </div>
        </div>

        {/* Filter Switcher */}
        <div className="flex items-center gap-2 self-start sm:self-auto shrink-0">
          <div className="flex items-center bg-slate-950/80 border border-slate-800 rounded-xl p-0.5 text-xs">
            <button
              type="button"
              onClick={() => setFilterMode('frequent')}
              className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg font-medium transition-all ${
                filterMode === 'frequent'
                  ? 'bg-amber-500 text-slate-950 font-bold shadow-sm'
                  : 'text-slate-400 hover:text-white'
              }`}
            >
              <Flame className="w-3.5 h-3.5" />
              <span>高频常用</span>
            </button>

            <button
              type="button"
              onClick={() => setFilterMode('recent')}
              className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg font-medium transition-all ${
                filterMode === 'recent'
                  ? 'bg-indigo-600 text-white font-bold shadow-sm'
                  : 'text-slate-400 hover:text-white'
              }`}
            >
              <Clock className="w-3.5 h-3.5" />
              <span>最近使用</span>
            </button>
          </div>
        </div>

      </div>

      {/* Content Area */}
      <div className="mt-4">
        {sortedItems.length > 0 ? (
          <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-3">
            {sortedItems.map((entry, index) => {
              const theme = getCategoryTheme(entry.category);

              const rankColor =
                index === 0 ? 'bg-amber-400/20 text-amber-300 border-amber-400/40' :
                index === 1 ? 'bg-slate-300/20 text-slate-200 border-slate-300/40' :
                index === 2 ? 'bg-amber-700/20 text-amber-200 border-amber-700/40' :
                'bg-slate-800/60 text-slate-400 border-slate-700/60';

              return (
                <div
                  key={entry.key}
                  onClick={() => openEntry(entry)}
                  className={`group relative bg-slate-950/60 hover:bg-slate-950 border border-slate-800/80 hover:border-slate-700 rounded-2xl p-3.5 flex items-center justify-between gap-3 cursor-pointer transition-all duration-200 shadow-sm hover:shadow-lg ${theme.accentHover}`}
                  title={`点击快速打开 ${entry.title}`}
                >
                  {/* Left: Icon with Status Indicator */}
                  <div className="flex items-center gap-3 min-w-0">

                    <div className="relative shrink-0">
                      <div className={`p-2.5 rounded-xl border ${theme.avatarBg} transition-transform group-hover:scale-105 duration-200`}>
                        {getCategoryIcon(entry.category)}
                      </div>

                      {entry.version ? (
                        <div
                          className="absolute -top-1.5 -right-1.5 pointer-events-none"
                          title={`版本: v${entry.version.replace(/^v/i, '')}`}
                        >
                          <span className="px-1 py-0.2 rounded text-[8px] font-mono font-bold bg-slate-950/90 text-indigo-300 border border-indigo-500/30">
                            v{entry.version.replace(/^v/i, '')}
                          </span>
                        </div>
                      ) : null}

                      {entry.kind === 'PROJECT' ? (
                        <div
                          className="absolute -bottom-0.5 -right-0.5 flex items-center justify-center pointer-events-none"
                          title={
                            entry.isRunning
                              ? entry.port
                                ? `运行中 (:${entry.port})`
                                : '运行中（未上报端口）'
                              : '已停止'
                          }
                        >
                          {entry.isRunning ? (
                            <div className="relative flex items-center justify-center">
                              <span className="animate-ping absolute inline-flex h-3 w-3 rounded-full bg-emerald-400 opacity-75"></span>
                              <span className="relative inline-flex rounded-full h-2.5 w-2.5 bg-emerald-500 border-2 border-slate-900"></span>
                            </div>
                          ) : (
                            <span className="inline-flex rounded-full h-2 w-2 bg-slate-500 border border-slate-900"></span>
                          )}
                        </div>
                      ) : null}
                    </div>

                    {/* Middle: Title, Rank & Stats */}
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center gap-1.5">
                        <span className={`text-[10px] font-mono px-1.5 py-0.2 rounded border font-semibold ${rankColor}`}>
                          #{index + 1}
                        </span>
                        <h4 className="text-xs sm:text-sm font-bold text-white group-hover:text-amber-400 transition-colors truncate">
                          {entry.title}
                        </h4>
                        {entry.kind === 'CUSTOM_APP' && (
                          <span className="text-[9px] font-mono px-1 py-0.2 rounded bg-slate-800/80 text-slate-400 border border-slate-700/60 shrink-0">
                            手工应用
                          </span>
                        )}
                      </div>

                      <div className="flex items-center gap-2 mt-1 text-[11px] font-mono text-slate-400">
                        <span className="flex items-center gap-1 text-amber-400/90 font-medium">
                          <Zap className="w-3 h-3" />
                          <span>{entry.count} 次使用</span>
                        </span>
                        <span>•</span>
                        <span>{formatTimeAgo(entry.lastVisitedAt)}</span>
                        {entry.likeCount > 0 && (
                          <>
                            <span>•</span>
                            <span className={`flex items-center gap-1 ${entry.likedByMe ? 'text-rose-300' : ''}`}>
                              <ThumbsUp className={`w-3 h-3 ${entry.likedByMe ? 'fill-rose-300 text-rose-300' : ''}`} />
                              <span>{entry.likeCount}</span>
                            </span>
                          </>
                        )}
                      </div>
                    </div>

                  </div>

                  {/* Right: Quick Launch Button on Hover */}
                  <div className="shrink-0 flex items-center">
                    <button
                      type="button"
                      className="p-2 rounded-xl bg-slate-800/80 group-hover:bg-amber-500 group-hover:text-slate-950 text-slate-400 transition-all shadow-sm"
                      title="立即进入工作流"
                    >
                      <ArrowUpRight className="w-4 h-4 transition-transform group-hover:translate-x-0.5 group-hover:-translate-y-0.5" />
                    </button>
                  </div>

                </div>
              );
            })}
          </div>
        ) : (
          /* Empty state */
          <div className="bg-slate-950/40 border border-slate-800/60 rounded-2xl p-6 text-center">
            <div className="w-10 h-10 rounded-2xl bg-slate-800/80 text-slate-400 flex items-center justify-center mx-auto mb-2.5">
              <Compass className="w-5 h-5" />
            </div>
            <h4 className="text-sm font-semibold text-slate-300">
              暂无访问记录
            </h4>
            <p className="text-xs text-slate-500 mt-1 max-w-md mx-auto">
              当您在下方门户点击「进入应用」或体验各系统时，系统会在服务端记录访问并自动汇总最高频的入口在此建立快捷通道。
            </p>
            {suggestions.length > 0 && (
              <div className="mt-3 flex items-center justify-center gap-2 flex-wrap">
                <span className="text-xs text-slate-400">推荐快捷体验：</span>
                {suggestions.map((suggestion) => (
                  <button
                    key={suggestion.key}
                    type="button"
                    onClick={() => openEntry(suggestion)}
                    className="text-xs font-medium text-indigo-400 hover:text-indigo-300 bg-indigo-500/10 hover:bg-indigo-500/20 px-2.5 py-1 rounded-lg border border-indigo-500/20 transition-colors flex items-center gap-1"
                  >
                    <span>{suggestion.title}</span>
                    <ArrowUpRight className="w-3 h-3" />
                  </button>
                ))}
              </div>
            )}
          </div>
        )}
      </div>

    </div>
  );
};
