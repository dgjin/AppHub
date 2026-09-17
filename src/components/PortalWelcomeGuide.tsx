import React, { useState } from 'react';
import { 
  Sparkles, 
  Star, 
  FolderGit2, 
  ArrowRight, 
  Compass, 
  Check, 
  Plus, 
  ChevronDown, 
  ChevronUp,
  SlidersHorizontal,
  BookmarkCheck
} from 'lucide-react';
import { Project } from '../types';

interface PortalWelcomeGuideProps {
  projects: Project[];
  favoritesCount: number;
  userFavorites: Set<string>;
  onToggleFavorite: (projectId: string, e?: React.MouseEvent) => void;
  onBatchAddFavorites: (projectIds: string[]) => void;
  onNavigateToProjects?: () => void;
  getCategoryTheme: (category: string) => {
    badge: string;
    avatarBg: string;
    accentHover: string;
    enterBtn: string;
  };
  getCategoryIcon: (category: string) => React.ReactNode;
}

export const PortalWelcomeGuide: React.FC<PortalWelcomeGuideProps> = ({
  projects,
  favoritesCount,
  userFavorites,
  onToggleFavorite,
  onBatchAddFavorites,
  onNavigateToProjects,
  getCategoryTheme,
  getCategoryIcon
}) => {
  const [isDismissed, setIsDismissed] = useState<boolean>(() => {
    try {
      return localStorage.getItem('apphub_portal_welcome_dismissed') === 'true';
    } catch {
      return false;
    }
  });

  const [isExpanded, setIsExpanded] = useState<boolean>(true);
  const [addedBatchSuccess, setAddedBatchSuccess] = useState<boolean>(false);

  // Suggested projects for initial favoriting (filter out those already favorited)
  const unFavoritedProjects = projects.filter(p => !userFavorites.has(p.id));
  const suggestedProjects = unFavoritedProjects.slice(0, 3);

  const handleDismiss = () => {
    setIsDismissed(true);
    try {
      localStorage.setItem('apphub_portal_welcome_dismissed', 'true');
    } catch {}
  };

  const handleReopen = () => {
    setIsDismissed(false);
    setIsExpanded(true);
    try {
      localStorage.removeItem('apphub_portal_welcome_dismissed');
    } catch {}
  };

  const handleBatchAdd = () => {
    if (suggestedProjects.length === 0) return;
    onBatchAddFavorites(suggestedProjects.map(p => p.id));
    setAddedBatchSuccess(true);
    setTimeout(() => setAddedBatchSuccess(false), 2500);
  };

  // If user previously closed it, provide a clean small pill to reopen anytime
  if (isDismissed) {
    return (
      <div className="flex items-center justify-end">
        <button
          type="button"
          onClick={handleReopen}
          className="flex items-center gap-1.5 px-3 py-1.5 rounded-full text-xs font-mono bg-indigo-500/10 hover:bg-indigo-500/20 text-indigo-300 border border-indigo-500/30 transition-all shadow-sm"
        >
          <Sparkles className="w-3.5 h-3.5 text-indigo-400" />
          <span>查看新手欢迎指引与快速收藏</span>
        </button>
      </div>
    );
  }

  return (
    <div className="relative overflow-hidden bg-gradient-to-br from-indigo-950/40 via-slate-900/90 to-purple-950/30 border border-indigo-500/30 rounded-3xl p-5 sm:p-6 shadow-xl backdrop-blur-md transition-all">
      
      {/* Decorative ambient background orb */}
      <div className="absolute top-0 right-0 w-72 h-72 bg-indigo-500/10 rounded-full blur-3xl pointer-events-none -mr-12 -mt-12" />

      {/* Header Bar */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4 pb-4 border-b border-indigo-500/20">
        <div className="flex items-start sm:items-center gap-3">
          <div className="p-2.5 rounded-2xl bg-indigo-500/20 border border-indigo-400/30 text-indigo-300 shadow-inner shrink-0">
            <Sparkles className="w-5 h-5 text-indigo-400" />
          </div>
          <div>
            <div className="flex items-center gap-2 flex-wrap">
              <h3 className="text-base sm:text-lg font-bold text-white tracking-tight">
                欢迎使用 AppHub 统一门户中心
              </h3>
              <span className="px-2.5 py-0.5 text-[10px] font-mono font-semibold rounded-full bg-indigo-500/20 text-indigo-200 border border-indigo-400/30">
                新手工作台向导
              </span>
              {favoritesCount < 2 && (
                <span className="px-2 py-0.5 text-[10px] font-mono rounded-full bg-amber-500/10 text-amber-300 border border-amber-500/30">
                  当前仅收藏 {favoritesCount} 个应用
                </span>
              )}
            </div>
            <p className="text-xs text-slate-300 mt-1 max-w-2xl leading-relaxed">
              这里是多项目微服务与业务前端的一站式访问平台。添加常用收藏后，您可在此快速直达高频应用并掌握其实时运行状态。
            </p>
          </div>
        </div>

        {/* Top Actions: Toggle / Dismiss */}
        <div className="flex items-center gap-2 self-end sm:self-auto shrink-0">
          <button
            type="button"
            onClick={() => setIsExpanded(!isExpanded)}
            className="flex items-center gap-1 px-3 py-1.5 rounded-xl bg-slate-800/80 hover:bg-slate-800 text-slate-300 hover:text-white border border-slate-700/80 text-xs transition-colors"
          >
            <span>{isExpanded ? '收起指引' : '展开指引'}</span>
            {isExpanded ? <ChevronUp className="w-3.5 h-3.5" /> : <ChevronDown className="w-3.5 h-3.5" />}
          </button>
          <button
            type="button"
            onClick={handleDismiss}
            className="px-3 py-1.5 rounded-xl bg-slate-800/50 hover:bg-slate-800 text-slate-400 hover:text-slate-200 border border-slate-700/50 text-xs transition-colors"
            title="关闭指引（可在右上角随时重新开启）"
          >
            我知道了
          </button>
        </div>
      </div>

      {/* Expanded Content */}
      {isExpanded && (
        <div className="mt-5 space-y-5">
          
          {/* 3 Step Interactive Process Cards */}
          <div className="grid grid-cols-1 md:grid-cols-3 gap-3.5">
            
            {/* Step 1 */}
            <div className="bg-slate-950/60 border border-indigo-500/20 rounded-2xl p-4 flex flex-col justify-between group hover:border-indigo-500/40 transition-colors">
              <div>
                <div className="flex items-center justify-between">
                  <span className="w-6 h-6 rounded-full bg-indigo-500/20 text-indigo-300 border border-indigo-500/30 flex items-center justify-center text-xs font-mono font-bold">
                    1
                  </span>
                  <FolderGit2 className="w-4 h-4 text-indigo-400" />
                </div>
                <h4 className="text-xs sm:text-sm font-bold text-white mt-3">
                  探索本地项目工程
                </h4>
                <p className="text-xs text-slate-400 mt-1.5 leading-relaxed">
                  在「应用管理模块」查看系统自动扫描出的 Node.js、Python、Go 等微服务与前端代码库。
                </p>
              </div>

              {onNavigateToProjects && (
                <button
                  type="button"
                  onClick={onNavigateToProjects}
                  className="mt-4 w-full flex items-center justify-center gap-1.5 py-2 px-3 rounded-xl bg-indigo-600 hover:bg-indigo-500 text-white text-xs font-medium transition-colors shadow-sm"
                >
                  <span>前往应用管理中心</span>
                  <ArrowRight className="w-3.5 h-3.5" />
                </button>
              )}
            </div>

            {/* Step 2 */}
            <div className="bg-slate-950/60 border border-indigo-500/20 rounded-2xl p-4 flex flex-col justify-between group hover:border-amber-500/40 transition-colors">
              <div>
                <div className="flex items-center justify-between">
                  <span className="w-6 h-6 rounded-full bg-amber-500/20 text-amber-300 border border-amber-500/30 flex items-center justify-center text-xs font-mono font-bold">
                    2
                  </span>
                  <Star className="w-4 h-4 text-amber-400" />
                </div>
                <h4 className="text-xs sm:text-sm font-bold text-white mt-3">
                  一键星标加入常用收藏
                </h4>
                <p className="text-xs text-slate-400 mt-1.5 leading-relaxed">
                  点击项目卡片右上角星标 ⭐ 即可固定。收藏后可使用「我的收藏」专属过滤随时切换。
                </p>
              </div>

              <div className="mt-4 flex items-center justify-between text-xs text-slate-400 font-mono bg-slate-900/80 px-3 py-2 rounded-xl border border-slate-800">
                <span>已收藏:</span>
                <span className="text-amber-400 font-bold">{favoritesCount} 个应用</span>
              </div>
            </div>

            {/* Step 3 */}
            <div className="bg-slate-950/60 border border-indigo-500/20 rounded-2xl p-4 flex flex-col justify-between group hover:border-purple-500/40 transition-colors">
              <div>
                <div className="flex items-center justify-between">
                  <span className="w-6 h-6 rounded-full bg-purple-500/20 text-purple-300 border border-purple-500/30 flex items-center justify-center text-xs font-mono font-bold">
                    3
                  </span>
                  <SlidersHorizontal className="w-4 h-4 text-purple-400" />
                </div>
                <h4 className="text-xs sm:text-sm font-bold text-white mt-3">
                  自由拖动与工作流排序
                </h4>
                <p className="text-xs text-slate-400 mt-1.5 leading-relaxed">
                  在下方应用网格中按住卡片直接拖拽，打造最契合团队操作习惯的视觉工作流。
                </p>
              </div>

              <div className="mt-4 flex items-center justify-between text-xs text-slate-400 font-mono bg-slate-900/80 px-3 py-2 rounded-xl border border-slate-800">
                <span>支持状态:</span>
                <span className="text-emerald-400 font-bold">自动云端记忆</span>
              </div>
            </div>

          </div>

          {/* Interactive Quick Pick Section for Adding Favorites */}
          {suggestedProjects.length > 0 && (
            <div className="bg-slate-950/70 border border-indigo-500/30 rounded-2xl p-4">
              <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 mb-3">
                <div className="flex items-center gap-2">
                  <BookmarkCheck className="w-4 h-4 text-amber-400" />
                  <span className="text-xs sm:text-sm font-bold text-white">
                    智能推荐：快速将以下项目设为常用收藏
                  </span>
                </div>
                
                <button
                  type="button"
                  onClick={handleBatchAdd}
                  disabled={addedBatchSuccess}
                  className="flex items-center gap-1.5 px-3 py-1.5 rounded-xl bg-amber-500 hover:bg-amber-400 text-slate-950 font-bold text-xs transition-colors shadow-sm shrink-0 self-start sm:self-auto disabled:opacity-80"
                >
                  {addedBatchSuccess ? (
                    <>
                      <Check className="w-3.5 h-3.5" />
                      <span>已全部添加！</span>
                    </>
                  ) : (
                    <>
                      <Star className="w-3.5 h-3.5 fill-current" />
                      <span>一键批量收藏推荐应用 ({suggestedProjects.length})</span>
                    </>
                  )}
                </button>
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-3 gap-2.5">
                {suggestedProjects.map((project) => {
                  const category = project.portalConfig?.category || 'frontend';
                  const theme = getCategoryTheme(category);
                  const isFav = userFavorites.has(project.id);

                  return (
                    <div
                      key={project.id}
                      className="bg-slate-900/90 border border-slate-800 rounded-xl p-2.5 flex items-center justify-between gap-2.5 hover:border-indigo-500/40 transition-colors"
                    >
                      <div className="flex items-center gap-2.5 min-w-0">
                        <div className="relative shrink-0">
                          <div className={`p-2 rounded-lg border ${theme.avatarBg}`}>
                            {getCategoryIcon(category)}
                          </div>
                          {project.version ? (
                            <div 
                              className="absolute -top-1.5 -right-1.5 pointer-events-none"
                              title={`版本: v${project.version.replace(/^v/i, '')}`}
                            >
                              <span className="px-1 py-0.2 rounded text-[8px] font-mono font-bold bg-slate-950/90 text-indigo-300 border border-indigo-500/30">
                                v{project.version.replace(/^v/i, '')}
                              </span>
                            </div>
                          ) : null}
                        </div>
                        <div className="min-w-0">
                          <div className="text-xs font-bold text-white truncate">
                            {project.portalConfig?.portalTitle || project.name}
                          </div>
                          <div className="text-[10px] text-slate-400 truncate mt-0.5">
                            {project.framework || project.ecosystem}
                          </div>
                        </div>
                      </div>

                      <button
                        type="button"
                        onClick={(e) => onToggleFavorite(project.id, e)}
                        className={`p-1.5 rounded-lg border text-xs flex items-center gap-1 transition-colors shrink-0 ${
                          isFav
                            ? 'bg-amber-500/20 text-amber-300 border-amber-500/40'
                            : 'bg-slate-800 hover:bg-slate-700 text-slate-300 border-slate-700'
                        }`}
                        title={isFav ? '已在收藏中' : '加入收藏'}
                      >
                        <Star className={`w-3.5 h-3.5 ${isFav ? 'fill-amber-400 text-amber-400' : ''}`} />
                        <span className="text-[11px]">{isFav ? '已收藏' : '收藏'}</span>
                      </button>
                    </div>
                  );
                })}
              </div>
            </div>
          )}

        </div>
      )}

    </div>
  );
};
