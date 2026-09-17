import React, { useState, useMemo } from 'react';
import { 
  Globe, 
  ExternalLink, 
  BookOpen, 
  Sparkles, 
  Layout, 
  Server, 
  Database, 
  Cpu, 
  Search, 
  Star,
  Check,
  Copy,
  Info,
  ArrowUpRight,
  HelpCircle,
  GripVertical,
  RotateCcw,
  ArrowUpDown,
  ArrowRight,
  FolderGit2,
  ThumbsUp,
  PlusCircle,
  Pencil
} from 'lucide-react';
import type { Project } from '../types';
import type { CustomApp, PortalInteraction, TargetKind } from '../api/types';
import { api } from '../api/endpoints';
import { PortalWelcomeGuide } from './PortalWelcomeGuide';
import { AccessHistoryPanel } from './AccessHistoryPanel';

interface PortalViewProps {
  projects: Project[];
  /** Hand-registered portal apps; every enabled account reads the same shared list. */
  customApps?: CustomApp[];
  /** Server-recorded visits/likes for the targets currently visible to the caller. */
  interactions?: PortalInteraction[];
  /** ADMIN accounts additionally register, edit and delete hand-registered apps. */
  isAdmin?: boolean;
  onOpenWebPreview: (project: Project) => void;
  onOpenDetail?: (project: Project, tab?: string) => void;
  /** Server-backed favorite toggle; favorite state is derived from projects. */
  onToggleFavorite?: (project: Project) => void;
  onNavigateToProjects?: () => void;
  /** Idempotent like assignment; the refreshed interactions carry the new state. */
  onToggleLike?: (targetKind: TargetKind, targetId: string, liked: boolean) => void;
  /** Appends one real visit row when an app is opened. */
  onRecordVisit?: (targetKind: TargetKind, targetId: string) => void;
  /** ADMIN: open the hand-registration form. */
  onAddCustomApp?: () => void;
  /** ADMIN: edit one hand-registered app as it was read. */
  onEditCustomApp?: (app: CustomApp) => void;
}

/** AUTO reads the app's own favicon client-side; URL loads the linked image; UPLOAD reads the contract icon endpoint. */
function faviconUrl(appUrl: string): string | null {
  try {
    return `${new URL(appUrl).origin}/favicon.ico`;
  } catch {
    return null;
  }
}

const CustomAppIcon: React.FC<{
  app: CustomApp;
  category: string;
  getCategoryIcon: (category: string) => React.ReactNode;
}> = ({ app, category, getCategoryIcon }) => {
  const [failed, setFailed] = useState(false);
  const src = failed
    ? null
    : app.iconType === 'URL'
      ? app.iconUrl
      : app.iconType === 'UPLOAD'
        ? api.portal.customApps.iconPath(app.id, app.version)
        : faviconUrl(app.url);

  if (!src) {
    return (
      <div className="p-3.5 rounded-2xl border bg-slate-800 border-slate-700 text-indigo-400">
        {getCategoryIcon(category)}
      </div>
    );
  }
  return (
    <img
      src={src}
      alt={`${app.name} 图标`}
      className="w-[52px] h-[52px] rounded-2xl border border-slate-700 bg-slate-950 object-contain p-1"
      onError={() => setFailed(true)}
    />
  );
};

const LikeButton: React.FC<{
  likedByMe: boolean;
  likeCount: number;
  onToggle: (liked: boolean) => void;
  title?: string;
}> = ({ likedByMe, likeCount, onToggle, title }) => (
  <button
    onClick={(e) => {
      e.stopPropagation();
      onToggle(!likedByMe);
    }}
    className={`flex items-center gap-1 px-1.5 py-1 rounded-xl text-[11px] font-mono transition-colors ${
      likedByMe
        ? 'text-rose-300 bg-rose-500/10 hover:bg-rose-500/20'
        : 'text-slate-400 hover:text-rose-300 hover:bg-slate-800/80'
    }`}
    title={title ?? (likedByMe ? '取消点赞' : '为该应用点赞')}
  >
    <ThumbsUp className={`w-4 h-4 ${likedByMe ? 'fill-rose-300 text-rose-300' : ''}`} />
    <span>{likeCount}</span>
  </button>
);

export const PortalView: React.FC<PortalViewProps> = ({
  projects,
  customApps = [],
  interactions = [],
  isAdmin = false,
  onOpenWebPreview,
  onOpenDetail,
  onToggleFavorite,
  onNavigateToProjects,
  onToggleLike,
  onRecordVisit,
  onAddCustomApp,
  onEditCustomApp
}) => {
  const [searchQuery, setSearchQuery] = useState('');
  const [selectedCategory, setSelectedCategory] = useState<string>('all');
  const [copiedId, setCopiedId] = useState<string | null>(null);
  const [favoriteOnly, setFavoriteOnly] = useState(false);

  // Favorites are server state (project.isFavorite); the portal never keeps a
  // second local copy that could diverge from it.
  const userFavorites = useMemo(
    () => new Set(projects.filter(p => p.isFavorite).map(p => p.id)),
    [projects]
  );

  // Custom Drag-and-Drop Priority Order persistence
  const [customOrder, setCustomOrder] = useState<string[]>(() => {
    try {
      const saved = localStorage.getItem('apphub_portal_custom_order');
      return saved ? JSON.parse(saved) : [];
    } catch {
      return [];
    }
  });

  // Visits and likes are server state: opening an app appends a real visit row
  // and every counter below comes from GET /portal/interactions - the browser
  // keeps no second, locally invented copy that could diverge.
  const interactionMap = useMemo(() => {
    const map = new Map<string, PortalInteraction>();
    interactions.forEach((row) => map.set(`${row.targetKind}:${row.targetId}`, row));
    return map;
  }, [interactions]);

  const interactionFor = (targetKind: TargetKind, targetId: string): PortalInteraction | undefined =>
    interactionMap.get(`${targetKind}:${targetId}`);

  const handleOpenApp = (project: Project) => {
    onRecordVisit?.('PROJECT', project.id);
    onOpenWebPreview(project);
  };

  const handleOpenCustomApp = (app: CustomApp) => {
    onRecordVisit?.('CUSTOM_APP', app.id);
    // Hand-registered apps are already-published external deployments; they open in a new tab.
    window.open(app.url, '_blank', 'noopener,noreferrer');
  };

  // Drag state tracking
  const [draggedProjectId, setDraggedProjectId] = useState<string | null>(null);
  const [dragOverProjectId, setDragOverProjectId] = useState<string | null>(null);

  // Favorites are toggled on the server (PUT /projects/{id}/favorite); the
  // refreshed project list is the single source of truth.
  const toggleFavorite = (projectId: string, e?: React.MouseEvent) => {
    if (e) e.stopPropagation();
    const project = projects.find(p => p.id === projectId);
    if (!project) return;
    onToggleFavorite?.(project);
  };

  // Batch adds only unfavorited projects so a loop of toggles cannot flip an
  // already-favorite project back off.
  const batchAddFavorites = (projectIds: string[]) => {
    projectIds.forEach(id => {
      const project = projects.find(p => p.id === id);
      if (project && !project.isFavorite) {
        onToggleFavorite?.(project);
      }
    });
  };

  const handleCopyLink = (url: string, id: string, e: React.MouseEvent) => {
    e.stopPropagation();
    navigator.clipboard.writeText(url);
    setCopiedId(id);
    setTimeout(() => setCopiedId(null), 1800);
  };

  // Only published applications
  const publishedProjects = useMemo(() => {
    return projects.filter(p => p.portalConfig?.isPublished !== false);
  }, [projects]);

  // Apply custom drag order to published projects
  const orderedProjects = useMemo(() => {
    if (customOrder.length === 0) return publishedProjects;
    const orderMap = new Map<string, number>();
    customOrder.forEach((id, idx) => orderMap.set(id, idx));

    return [...publishedProjects].sort((a, b) => {
      const orderA = orderMap.has(a.id) ? (orderMap.get(a.id) as number) : 9999;
      const orderB = orderMap.has(b.id) ? (orderMap.get(b.id) as number) : 9999;
      return orderA - orderB;
    });
  }, [publishedProjects, customOrder]);

  // Drag and Drop handlers
  const handleDragStart = (e: React.DragEvent, id: string) => {
    setDraggedProjectId(id);
    e.dataTransfer.effectAllowed = 'move';
    e.dataTransfer.setData('text/plain', id);
  };

  const handleDragOver = (e: React.DragEvent, id: string) => {
    e.preventDefault();
    e.dataTransfer.dropEffect = 'move';
    if (dragOverProjectId !== id) {
      setDragOverProjectId(id);
    }
  };

  const handleDrop = (e: React.DragEvent, targetId: string) => {
    e.preventDefault();
    if (!draggedProjectId || draggedProjectId === targetId) {
      setDraggedProjectId(null);
      setDragOverProjectId(null);
      return;
    }

    const currentIds = orderedProjects.map(p => p.id);
    const fromIndex = currentIds.indexOf(draggedProjectId);
    const toIndex = currentIds.indexOf(targetId);

    if (fromIndex !== -1 && toIndex !== -1) {
      const newIds = [...currentIds];
      const [moved] = newIds.splice(fromIndex, 1);
      newIds.splice(toIndex, 0, moved);

      setCustomOrder(newIds);
      try {
        localStorage.setItem('apphub_portal_custom_order', JSON.stringify(newIds));
      } catch {}
    }

    setDraggedProjectId(null);
    setDragOverProjectId(null);
  };

  const handleDragEnd = () => {
    setDraggedProjectId(null);
    setDragOverProjectId(null);
  };

  const handleResetOrder = () => {
    setCustomOrder([]);
    try {
      localStorage.removeItem('apphub_portal_custom_order');
    } catch {}
  };

  // Statistics (project entries and hand-registered apps count together)
  const runningCount = publishedProjects.filter(p => p.process.status === 'running').length;
  const categoriesCount = useMemo(() => {
    const countFor = (category: string) =>
      publishedProjects.filter(p => (p.portalConfig?.category || 'other') === category).length +
      customApps.filter(a => (a.category || 'other') === category).length;
    return {
      ai: countFor('ai'),
      frontend: countFor('frontend'),
      backend: countFor('backend'),
      infra: countFor('infra'),
      tools: countFor('tools'),
    };
  }, [publishedProjects, customApps]);

  // Hand-registered apps may carry free-text categories; each distinct one gets a pill.
  const extraCategories = useMemo(() => {
    const base = new Set(['ai', 'frontend', 'backend', 'infra', 'tools']);
    return Array.from(
      new Set(customApps.map(a => (a.category || '').trim()).filter(c => c !== '' && !base.has(c))),
    ).sort();
  }, [customApps]);

  const categoryPills = useMemo(() => {
    return [
      { id: 'all', label: '全部应用', count: publishedProjects.length + customApps.length },
      { id: 'ai', label: 'AI 智能助手', count: categoriesCount.ai },
      { id: 'frontend', label: 'Web 应用', count: categoriesCount.frontend },
      { id: 'backend', label: '微服务与API', count: categoriesCount.backend },
      { id: 'infra', label: '基础数据库', count: categoriesCount.infra },
      { id: 'tools', label: '实用工具箱', count: categoriesCount.tools },
      ...extraCategories.map(category => ({
        id: category,
        label: category,
        count: customApps.filter(a => (a.category || '').trim() === category).length,
      })),
    ];
  }, [publishedProjects, customApps, categoriesCount, extraCategories]);

  // Filter projects by search, category and user favorites
  const filteredProjects = useMemo(() => {
    return orderedProjects.filter(project => {
      const portalConf = project.portalConfig;
      const title = portalConf?.portalTitle || project.name;
      const desc = portalConf?.portalDescription || project.description || '';
      const cat = portalConf?.category || 'other';

      const matchQuery = 
        title.toLowerCase().includes(searchQuery.toLowerCase()) ||
        desc.toLowerCase().includes(searchQuery.toLowerCase()) ||
        project.ecosystem.toLowerCase().includes(searchQuery.toLowerCase()) ||
        (project.framework && project.framework.toLowerCase().includes(searchQuery.toLowerCase()));

      const matchCat = selectedCategory === 'all' || cat === selectedCategory;
      const matchFav = !favoriteOnly || userFavorites.has(project.id);

      return matchQuery && matchCat && matchFav;
    });
  }, [orderedProjects, searchQuery, selectedCategory, favoriteOnly, userFavorites]);

  // The same search/category rules apply to hand-registered apps (favorites are project-only).
  const filteredCustomApps = useMemo(() => {
    return customApps.filter(app => {
      const category = (app.category || '').trim() || 'other';
      const query = searchQuery.toLowerCase();
      const matchQuery =
        searchQuery === '' ||
        app.name.toLowerCase().includes(query) ||
        app.description.toLowerCase().includes(query) ||
        category.toLowerCase().includes(query) ||
        app.url.toLowerCase().includes(query);

      const matchCat = selectedCategory === 'all' || category === selectedCategory;
      const matchFav = !favoriteOnly;

      return matchQuery && matchCat && matchFav;
    });
  }, [customApps, searchQuery, selectedCategory, favoriteOnly]);

  const getCategoryIcon = (cat: string) => {
    switch (cat) {
      case 'ai': return <Sparkles className="w-5 h-5 text-purple-400" />;
      case 'frontend': return <Layout className="w-5 h-5 text-cyan-400" />;
      case 'backend': return <Server className="w-5 h-5 text-emerald-400" />;
      case 'infra': return <Database className="w-5 h-5 text-amber-400" />;
      case 'tools': return <Cpu className="w-5 h-5 text-blue-400" />;
      default: return <Globe className="w-5 h-5 text-indigo-400" />;
    }
  };

  const getCategoryTheme = (cat: string) => {
    switch (cat) {
      case 'ai': 
        return {
          badge: 'bg-purple-500/10 text-purple-300 border-purple-500/20',
          avatarBg: 'bg-purple-500/10 border-purple-500/20 text-purple-400 group-hover:border-purple-400/40 group-hover:bg-purple-500/20',
          accentHover: 'hover:border-purple-500/40 hover:shadow-purple-500/10',
          enterBtn: 'bg-gradient-to-r from-purple-600 to-indigo-600 hover:from-purple-500 hover:to-indigo-500 text-white'
        };
      case 'frontend':
        return {
          badge: 'bg-cyan-500/10 text-cyan-300 border-cyan-500/20',
          avatarBg: 'bg-cyan-500/10 border-cyan-500/20 text-cyan-400 group-hover:border-cyan-400/40 group-hover:bg-cyan-500/20',
          accentHover: 'hover:border-cyan-500/40 hover:shadow-cyan-500/10',
          enterBtn: 'bg-gradient-to-r from-cyan-600 to-blue-600 hover:from-cyan-500 hover:to-blue-500 text-white'
        };
      case 'backend':
        return {
          badge: 'bg-emerald-500/10 text-emerald-300 border-emerald-500/20',
          avatarBg: 'bg-emerald-500/10 border-emerald-500/20 text-emerald-400 group-hover:border-emerald-400/40 group-hover:bg-emerald-500/20',
          accentHover: 'hover:border-emerald-500/40 hover:shadow-emerald-500/10',
          enterBtn: 'bg-gradient-to-r from-emerald-600 to-teal-600 hover:from-emerald-500 hover:to-teal-500 text-white'
        };
      case 'infra':
        return {
          badge: 'bg-amber-500/10 text-amber-300 border-amber-500/20',
          avatarBg: 'bg-amber-500/10 border-amber-500/20 text-amber-400 group-hover:border-amber-400/40 group-hover:bg-amber-500/20',
          accentHover: 'hover:border-amber-500/40 hover:shadow-amber-500/10',
          enterBtn: 'bg-gradient-to-r from-amber-600 to-orange-600 hover:from-amber-500 hover:to-orange-500 text-white'
        };
      case 'tools':
        return {
          badge: 'bg-blue-500/10 text-blue-300 border-blue-500/20',
          avatarBg: 'bg-blue-500/10 border-blue-500/20 text-blue-400 group-hover:border-blue-400/40 group-hover:bg-blue-500/20',
          accentHover: 'hover:border-blue-500/40 hover:shadow-blue-500/10',
          enterBtn: 'bg-gradient-to-r from-blue-600 to-indigo-600 hover:from-blue-500 hover:to-indigo-500 text-white'
        };
      default:
        return {
          badge: 'bg-slate-800 text-slate-300 border-slate-700',
          avatarBg: 'bg-slate-800 border-slate-700 text-indigo-400 group-hover:border-indigo-400/40 group-hover:bg-indigo-500/20',
          accentHover: 'hover:border-indigo-500/40 hover:shadow-indigo-500/10',
          enterBtn: 'bg-indigo-600 hover:bg-indigo-500 text-white'
        };
    }
  };

  return (
    <div className="space-y-6 animate-fadeIn">
      
      {/* Friendly User Greeting & Portal Header */}
      <div className="relative overflow-hidden bg-gradient-to-b from-slate-900 via-slate-900/90 to-slate-950 border border-slate-800/80 rounded-3xl p-6 sm:p-8 shadow-xl">
        <div className="relative z-10 flex flex-col md:flex-row items-start md:items-center justify-between gap-6">
          <div className="space-y-2.5 max-w-2xl">
            <div className="flex items-center gap-2">
              <span className="p-1.5 bg-indigo-500/10 text-indigo-400 border border-indigo-500/20 rounded-xl">
                <Globe className="w-4 h-4" />
              </span>
              <span className="text-xs font-semibold tracking-wider uppercase text-indigo-400 font-mono">
                Unified App Portal
              </span>
              <span className="px-2 py-0.5 text-[10px] bg-slate-800 text-slate-400 rounded-full border border-slate-700">
                用户专属访问入口
              </span>
            </div>
            <h2 className="text-2xl sm:text-3xl font-extrabold text-white tracking-tight">
              应用服务统一入口
            </h2>
            <p className="text-xs sm:text-sm text-slate-300 leading-relaxed">
              面向使用者的直观应用导航中心。点击任意卡片即可直接进入体验；可按住卡片左上方滑块进行<strong>拖拽排序</strong>，自由定制您的首选工作台优先级。
            </p>
          </div>

          {/* Quick Statistics Overview for Users */}
          <div className="flex items-center gap-3 w-full md:w-auto shrink-0 font-mono">
            <div className="flex-1 md:flex-initial bg-slate-950/60 border border-slate-800/80 px-4 py-3 rounded-2xl text-center backdrop-blur-sm">
              <div className="text-[11px] text-slate-400">已收录应用</div>
              <div className="text-xl font-bold text-white mt-0.5">{publishedProjects.length + customApps.length}</div>
              <div className="text-[10px] text-indigo-400 mt-0.5">个就绪入口</div>
            </div>
            <div className="flex-1 md:flex-initial bg-slate-950/60 border border-slate-800/80 px-4 py-3 rounded-2xl text-center backdrop-blur-sm">
              <div className="text-[11px] text-slate-400">服务在线</div>
              <div className="text-xl font-bold text-emerald-400 mt-0.5 flex items-center justify-center gap-1.5">
                <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse"></span>
                {runningCount}
              </div>
              <div className="text-[10px] text-emerald-400/80 mt-0.5">实时就绪</div>
            </div>
            <div className="flex-1 md:flex-initial bg-slate-950/60 border border-slate-800/80 px-4 py-3 rounded-2xl text-center backdrop-blur-sm">
              <div className="text-[11px] text-slate-400">我的收藏</div>
              <div className="text-xl font-bold text-amber-400 mt-0.5 flex items-center justify-center gap-1">
                <Star className="w-3.5 h-3.5 fill-amber-400 text-amber-400" />
                {userFavorites.size}
              </div>
              <div className="text-[10px] text-amber-400/80 mt-0.5">常用快捷</div>
            </div>
          </div>
        </div>

        {/* Ambient subtle glow */}
        <div className="absolute top-0 right-0 w-80 h-80 bg-indigo-500/10 rounded-full blur-3xl pointer-events-none -mr-10 -mt-10"></div>
      </div>

      {/* Interactive Welcome Onboarding Guide for Portal & Favorites */}
      <PortalWelcomeGuide
        projects={publishedProjects}
        favoritesCount={userFavorites.size}
        userFavorites={userFavorites}
        onToggleFavorite={toggleFavorite}
        onBatchAddFavorites={batchAddFavorites}
        onNavigateToProjects={onNavigateToProjects}
        getCategoryTheme={getCategoryTheme}
        getCategoryIcon={getCategoryIcon}
      />

      {/* Frequent & Recent Access Panel (server-recorded visits and likes) */}
      <AccessHistoryPanel
        projects={publishedProjects}
        customApps={customApps}
        interactions={interactions}
        onOpenApp={handleOpenApp}
        onOpenCustomApp={handleOpenCustomApp}
        getCategoryTheme={getCategoryTheme}
        getCategoryIcon={getCategoryIcon}
      />

      {/* User Search & Category Navigation Bar */}
      <div className="flex flex-col md:flex-row items-center justify-between gap-3 bg-slate-900/70 border border-slate-800 p-3 rounded-2xl backdrop-blur-sm">
        
        {/* Instant Search Box */}
        <div className="relative w-full md:w-80">
          <Search className="w-4 h-4 text-slate-400 absolute left-3.5 top-1/2 -translate-y-1/2" />
          <input
            type="text"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="搜索您想要使用的应用、工具或平台..."
            className="w-full pl-10 pr-4 py-2 bg-slate-950 border border-slate-800 rounded-xl text-xs text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none transition-colors"
          />
        </div>

        {/* Category Filter Pills */}
        <div className="flex items-center gap-1.5 overflow-x-auto w-full md:w-auto pb-1 md:pb-0 text-xs font-medium">
          {categoryPills.map(tab => (
            <button
              key={tab.id}
              onClick={() => setSelectedCategory(tab.id)}
              className={`px-3 py-1.5 rounded-xl transition-all whitespace-nowrap flex items-center gap-1.5 ${
                selectedCategory === tab.id
                  ? 'bg-indigo-600 text-white shadow-sm font-semibold'
                  : 'bg-slate-800/80 text-slate-400 hover:text-white hover:bg-slate-700/80'
              }`}
            >
              <span>{tab.label}</span>
              <span className={`text-[10px] px-1.5 py-0.2 rounded-full font-mono ${
                selectedCategory === tab.id ? 'bg-black/20 text-white' : 'bg-slate-900 text-slate-400'
              }`}>
                {tab.count}
              </span>
            </button>
          ))}
        </div>

        {/* User Favorite & Drag Sorting Reset Controls */}
        <div className="flex items-center gap-2 shrink-0">

          {/* ADMIN: register a hand-added, already-published app */}
          {isAdmin && onAddCustomApp && (
            <button
              onClick={onAddCustomApp}
              className="flex items-center gap-1.5 px-3 py-2 rounded-xl text-xs font-semibold bg-indigo-600 hover:bg-indigo-500 text-white border border-indigo-500/60 transition-all shadow-sm shadow-indigo-600/20"
              title="登记一个已发布的访问地址，保存后立即在门户中展示"
            >
              <PlusCircle className="w-3.5 h-3.5" />
              <span>手工添加应用</span>
            </button>
          )}
          
          {/* Reset custom drag sorting if applied */}
          {customOrder.length > 0 && (
            <button
              onClick={handleResetOrder}
              className="flex items-center gap-1.5 px-3 py-2 rounded-xl text-xs font-medium bg-slate-800/80 hover:bg-slate-700/80 text-slate-300 hover:text-white border border-slate-700/80 transition-all shadow-sm"
              title="恢复系统初始默认应用顺序"
            >
              <RotateCcw className="w-3.5 h-3.5 text-indigo-400" />
              <span>重置排序</span>
            </button>
          )}

          <button
            onClick={() => setFavoriteOnly(!favoriteOnly)}
            className={`flex items-center gap-1.5 px-3 py-2 rounded-xl text-xs font-medium border transition-all ${
              favoriteOnly
                ? 'bg-amber-500/20 text-amber-300 border-amber-500/40'
                : 'bg-slate-800/80 text-slate-400 border-slate-700/80 hover:text-white'
            }`}
            title="筛选您收藏标记的常用应用"
          >
            <Star className={`w-3.5 h-3.5 ${favoriteOnly ? 'fill-amber-400 text-amber-400' : ''}`} />
            <span>我的收藏 ({userFavorites.size})</span>
          </button>
        </div>

      </div>

      {/* Sorting helper hint & Status indicator legend */}
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2 px-2 text-[11px] text-slate-400 font-mono">
        <div className="flex items-center gap-1.5">
          <ArrowUpDown className="w-3.5 h-3.5 text-indigo-400 shrink-0" />
          <span>提示：支持按住卡片直接拖拽调整展示优先级顺序（自动保存）</span>
        </div>
        
        <div className="flex items-center gap-3">
          <div className="flex items-center gap-1.5 text-slate-400">
            <span className="relative flex h-2 w-2">
              <span className="animate-ping absolute inline-flex h-full w-full rounded-full bg-emerald-400 opacity-75"></span>
              <span className="relative inline-flex rounded-full h-2 w-2 bg-emerald-500"></span>
            </span>
            <span>运行中 ({runningCount})</span>
          </div>
          <div className="flex items-center gap-1.5 text-slate-400">
            <span className="inline-flex rounded-full h-2 w-2 bg-slate-500"></span>
            <span>已停止 ({publishedProjects.length - runningCount})</span>
          </div>
          {customOrder.length > 0 && (
            <span className="text-indigo-400 bg-indigo-500/10 px-2 py-0.5 rounded-md border border-indigo-500/20">
              自定义排序已生效
            </span>
          )}
        </div>
      </div>

      {/* Application Cards Display Grid with Drag & Drop Reordering */}
      {filteredProjects.length === 0 && filteredCustomApps.length === 0 ? (
        favoriteOnly ? (
          /* Interactive Empty State specifically for Favorites */
          <div className="relative overflow-hidden bg-slate-900/60 border border-amber-500/30 rounded-3xl p-6 sm:p-8 space-y-6 text-center backdrop-blur-sm shadow-xl">
            <div className="max-w-xl mx-auto space-y-3">
              <div className="w-16 h-16 rounded-2xl bg-amber-500/10 border border-amber-500/30 flex items-center justify-center mx-auto text-amber-400 shadow-inner">
                <Star className="w-8 h-8 fill-amber-400/20" />
              </div>
              <div className="inline-flex items-center gap-1.5 px-2.5 py-0.5 rounded-full text-xs font-mono font-medium bg-amber-500/10 text-amber-300 border border-amber-500/20">
                <span>我的常用收藏为空</span>
              </div>
              <h3 className="text-base sm:text-lg font-bold text-white">
                暂未添加常用收藏应用
              </h3>
              <p className="text-xs text-slate-400 leading-relaxed">
                AppHub 门户支持将您团队最常用的业务前端、AI 助手与后台接口固定在首页。您可以前往「应用管理模块」探索所有代码工程并标星，或在下方直接点选推荐应用加入收藏。
              </p>

              {/* Action Buttons */}
              <div className="flex flex-wrap items-center justify-center gap-3 pt-2">
                {onNavigateToProjects && (
                  <button
                    type="button"
                    onClick={onNavigateToProjects}
                    className="flex items-center gap-2 px-4 py-2.5 bg-indigo-600 hover:bg-indigo-500 text-white rounded-xl text-xs font-semibold shadow-lg shadow-indigo-600/20 transition-all hover:scale-[1.02]"
                  >
                    <FolderGit2 className="w-4 h-4" />
                    <span>前往应用管理模块添加收藏</span>
                    <ArrowRight className="w-3.5 h-3.5" />
                  </button>
                )}

                {publishedProjects.length > 0 && (
                  <button
                    type="button"
                    onClick={() => {
                      const top3 = publishedProjects.slice(0, 3).map(p => p.id);
                      batchAddFavorites(top3);
                    }}
                    className="flex items-center gap-2 px-4 py-2.5 bg-amber-500/20 hover:bg-amber-500/30 text-amber-300 border border-amber-500/40 rounded-xl text-xs font-semibold transition-all hover:scale-[1.02]"
                  >
                    <Star className="w-4 h-4 fill-amber-400" />
                    <span>一键收藏热门推荐应用</span>
                  </button>
                )}

                <button
                  type="button"
                  onClick={() => setFavoriteOnly(false)}
                  className="px-4 py-2.5 bg-slate-800 hover:bg-slate-700 text-slate-300 hover:text-white rounded-xl text-xs font-medium border border-slate-700 transition-colors"
                >
                  显示全部应用 ({publishedProjects.length + customApps.length})
                </button>
              </div>
            </div>

            {/* Interactive Quick Add Grid */}
            {publishedProjects.length > 0 && (
              <div className="pt-5 border-t border-slate-800/80 max-w-4xl mx-auto">
                <div className="text-xs text-slate-400 font-mono text-left mb-3 flex flex-col sm:flex-row sm:items-center justify-between gap-1">
                  <span className="font-semibold text-slate-300">💡 点击下方卡片，直接加入「我的收藏」：</span>
                  <span className="text-[11px] text-slate-500">点选后应用将立刻在收藏列表中呈现</span>
                </div>
                <div className="grid grid-cols-1 sm:grid-cols-2 md:grid-cols-3 gap-3">
                  {publishedProjects.slice(0, 6).map(project => {
                    const category = project.portalConfig?.category || 'frontend';
                    const theme = getCategoryTheme(category);
                    const isFav = userFavorites.has(project.id);
                    const cardVersion = project.version?.replace(/^v/i, '');
                    return (
                      <div
                        key={project.id}
                        className="bg-slate-950/80 border border-slate-800 hover:border-amber-500/40 rounded-2xl p-3.5 flex items-center justify-between gap-3 text-left transition-all group"
                      >
                        <div className="flex items-center gap-3 min-w-0">
                          <div className="relative shrink-0">
                            <div className={`p-2 rounded-xl border ${theme.avatarBg}`}>
                              {getCategoryIcon(category)}
                            </div>
                            {cardVersion ? (
                              <div 
                                className="absolute -top-1.5 -right-1.5 pointer-events-none"
                                title={`版本: v${cardVersion}`}
                              >
                                <span className="px-1 py-0.2 rounded text-[8px] font-mono font-bold bg-slate-950/90 text-indigo-300 border border-indigo-500/30">
                                  v{cardVersion}
                                </span>
                              </div>
                            ) : null}
                          </div>
                          <div className="min-w-0">
                            <h5 className="text-xs font-bold text-white truncate group-hover:text-amber-300 transition-colors">
                              {project.portalConfig?.portalTitle || project.name}
                            </h5>
                            <p className="text-[11px] text-slate-400 truncate mt-0.5">
                              {project.portalConfig?.portalDescription || project.description || '业务协同与访问入口'}
                            </p>
                          </div>
                        </div>

                        <button
                          type="button"
                          onClick={() => toggleFavorite(project.id)}
                          className={`px-2.5 py-1.5 rounded-lg border text-xs font-medium flex items-center gap-1 shrink-0 transition-colors ${
                            isFav
                              ? 'bg-amber-500/20 text-amber-300 border-amber-500/40'
                              : 'bg-slate-800 hover:bg-amber-500/20 text-slate-300 hover:text-amber-300 border-slate-700 hover:border-amber-500/40'
                          }`}
                        >
                          <Star className={`w-3.5 h-3.5 ${isFav ? 'fill-amber-400 text-amber-400' : ''}`} />
                          <span>{isFav ? '已收藏' : '+ 收藏'}</span>
                        </button>
                      </div>
                    );
                  })}
                </div>
              </div>
            )}
          </div>
        ) : publishedProjects.length === 0 && customApps.length === 0 ? (
          /* Empty Portal (no projects published, no hand-registered apps) */
          <div className="text-center py-16 bg-slate-900/40 border border-slate-800 rounded-3xl p-6 space-y-4 max-w-lg mx-auto">
            <div className="w-14 h-14 rounded-2xl bg-indigo-500/10 border border-indigo-500/20 flex items-center justify-center mx-auto text-indigo-400">
              <Globe className="w-7 h-7" />
            </div>
            <div>
              <h3 className="text-base font-bold text-slate-200">门户暂无已发布应用</h3>
              <p className="text-xs text-slate-400 mt-1.5 leading-relaxed">
                当前项目库中尚未标记发布至门户的应用。请前往「应用管理模块」查看本地代码库，并一键发布至门户；
                管理员也可在应用管理中手工登记一个已发布的访问地址。
              </p>
            </div>
            <div className="flex flex-wrap items-center justify-center gap-3">
              {onNavigateToProjects && (
                <button
                  type="button"
                  onClick={onNavigateToProjects}
                  className="inline-flex items-center gap-2 px-4 py-2.5 bg-indigo-600 hover:bg-indigo-500 text-white rounded-xl text-xs font-medium transition-colors shadow-sm"
                >
                  <FolderGit2 className="w-4 h-4" />
                  <span>前往应用管理模块发布应用</span>
                  <ArrowRight className="w-3.5 h-3.5" />
                </button>
              )}
              {isAdmin && onAddCustomApp && (
                <button
                  type="button"
                  onClick={onAddCustomApp}
                  className="inline-flex items-center gap-2 px-4 py-2.5 bg-slate-800 hover:bg-slate-700 text-slate-200 rounded-xl text-xs font-medium border border-slate-700 transition-colors"
                >
                  <PlusCircle className="w-4 h-4" />
                  <span>手工添加门户应用</span>
                </button>
              )}
            </div>
          </div>
        ) : (
          /* Search / Filter empty state */
          <div className="text-center py-16 bg-slate-900/40 border border-slate-800 rounded-3xl p-6 space-y-3 max-w-md mx-auto">
            <Search className="w-12 h-12 text-slate-600 mx-auto" />
            <h3 className="text-base font-bold text-slate-300">未找到匹配的应用</h3>
            <p className="text-xs text-slate-400">
              没有搜索到与 &ldquo;{searchQuery || selectedCategory}&rdquo; 相关的应用，请尝试其他关键词或重置分类筛选。
            </p>
            <div className="flex items-center justify-center gap-2 pt-2">
              <button
                type="button"
                onClick={() => {
                  setSearchQuery('');
                  setSelectedCategory('all');
                }}
                className="px-4 py-2 bg-slate-800 hover:bg-slate-700 text-slate-200 rounded-xl text-xs font-medium transition-colors"
              >
                重置筛选条件
              </button>
            </div>
          </div>
        )
      ) : (
        <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-5">

          {/* Hand-registered apps: already-published external entries, opened in a new tab */}
          {filteredCustomApps.map((app) => {
            const category = (app.category || '').trim() || 'other';
            const theme = getCategoryTheme(category);
            const stats = interactionFor('CUSTOM_APP', app.id);
            const copyKey = `custom-${app.id}`;
            const isCopied = copiedId === copyKey;

            return (
              <div
                key={copyKey}
                onClick={() => handleOpenCustomApp(app)}
                className={`group cursor-pointer relative bg-slate-900/80 border rounded-3xl p-6 shadow-md transition-all duration-300 flex flex-col justify-between select-none border-slate-800 hover:border-slate-700 ${theme.accentHover} hover:shadow-xl`}
              >
                {/* Card Top / Header */}
                <div className="space-y-3.5">

                  <div className="flex items-start justify-between gap-2.5">

                    <div className="flex items-center gap-3">
                      {/* Registered icon: AUTO favicon / URL link / uploaded bytes */}
                      <div className="shrink-0 transition-all duration-300 ease-out group-hover:scale-110 group-hover:rotate-2">
                        <CustomAppIcon app={app} category={category} getCategoryIcon={getCategoryIcon} />
                      </div>

                      <div className="min-w-0">
                        <h3
                          className="text-base font-bold text-white group-hover:text-indigo-400 transition-colors truncate max-w-[140px]"
                          title={app.name}
                        >
                          {app.name}
                        </h3>
                      </div>
                    </div>

                    {/* Quick Like & ADMIN Edit */}
                    <div className="flex items-center gap-1.5 shrink-0">
                      <LikeButton
                        likedByMe={stats?.likedByMe ?? false}
                        likeCount={stats?.likeCount ?? 0}
                        onToggle={(liked) => onToggleLike?.('CUSTOM_APP', app.id, liked)}
                      />
                      {isAdmin && onEditCustomApp && (
                        <button
                          onClick={(e) => {
                            e.stopPropagation();
                            onEditCustomApp(app);
                          }}
                          className="p-1.5 text-slate-400 hover:text-indigo-300 hover:bg-slate-800/80 rounded-xl transition-colors"
                          title="编辑该门户条目（名称/说明/地址/图标）"
                        >
                          <Pencil className="w-4 h-4" />
                        </button>
                      )}
                    </div>
                  </div>

                  {/* Plain, Friendly Description */}
                  <p className="text-xs text-slate-300/90 leading-relaxed line-clamp-2 h-9">
                    {app.description}
                  </p>

                  {/* Meta chips: category, hand-registered marker, real visit count */}
                  <div className="flex flex-wrap items-center gap-2">
                    <span className={`px-2 py-0.5 text-[10px] font-medium rounded-full border ${theme.badge} shrink-0`}>
                      {app.category || '门户应用'}
                    </span>
                    <span className="text-[10px] font-mono text-indigo-300 bg-indigo-500/10 px-1.5 py-0.5 rounded border border-indigo-500/20">
                      手工登记
                    </span>
                    {stats && stats.visitCount > 0 ? (
                      <span
                        className="text-[10px] font-mono text-slate-400 bg-slate-800/70 px-1.5 py-0.5 rounded border border-slate-700/50"
                        title={`累计访问 ${stats.visitCount} 次，其中我访问 ${stats.myVisitCount} 次`}
                      >
                        {stats.visitCount} 次访问
                      </span>
                    ) : null}
                  </div>

                  {/* Quick Access URL Pill */}
                  <div
                    onClick={(e) => e.stopPropagation()}
                    className="flex items-center justify-between bg-slate-950/70 border border-slate-800/80 rounded-xl px-3 py-2 text-xs font-mono text-slate-400"
                  >
                    <div className="flex items-center gap-2 overflow-hidden truncate">
                      <Globe className="w-3.5 h-3.5 text-slate-400 shrink-0" />
                      <span className="truncate text-slate-300 select-all">{app.url}</span>
                    </div>

                    <button
                      onClick={(e) => handleCopyLink(app.url, copyKey, e)}
                      className="p-1 hover:bg-slate-800 text-slate-400 hover:text-white rounded-lg transition-colors shrink-0 ml-2"
                      title="复制访问链接"
                    >
                      {isCopied ? (
                        <span className="flex items-center gap-1 text-[10px] text-emerald-400 font-sans">
                          <Check className="w-3 h-3" /> 已复制
                        </span>
                      ) : (
                        <Copy className="w-3.5 h-3.5" />
                      )}
                    </button>
                  </div>

                </div>

                {/* Card Bottom / User Friendly Actions */}
                <div className="pt-4 border-t border-slate-800/80 mt-4 space-y-2.5">

                  {/* Primary Enter Action: opens the published address in a new tab and records the visit */}
                  <button
                    onClick={(e) => {
                      e.stopPropagation();
                      handleOpenCustomApp(app);
                    }}
                    className={`w-full flex items-center justify-center gap-2 py-2.5 px-4 rounded-xl text-xs font-bold shadow-md hover:shadow-lg transition-all ${theme.enterBtn}`}
                    title="在新窗口打开该已发布应用"
                  >
                    <span>进入应用</span>
                    <ArrowUpRight className="w-4 h-4" />
                  </button>

                  {/* Secondary: external link recording the visit, and the registrar */}
                  <div className="flex items-center justify-between text-xs text-slate-400 pt-0.5">
                    <span className="flex items-center gap-1.5 text-slate-400 text-[11px]">
                      <Info className="w-3.5 h-3.5" />
                      <span>{app.createdBy ? `由 ${app.createdBy} 登记` : '已发布应用入口'}</span>
                    </span>

                    <a
                      href={app.url}
                      target="_blank"
                      rel="noreferrer"
                      onClick={(e) => {
                        e.stopPropagation();
                        onRecordVisit?.('CUSTOM_APP', app.id);
                      }}
                      className="flex items-center gap-1.5 text-slate-400 hover:text-white transition-colors"
                      title="在浏览器新窗口直接打开应用并记录本次访问"
                    >
                      <span>新窗口打开</span>
                      <ExternalLink className="w-3 h-3" />
                    </a>
                  </div>

                </div>

              </div>
            );
          })}

          {filteredProjects.map((project) => {
            const portalConf = project.portalConfig;
            const title = portalConf?.portalTitle || project.name;
            const desc = portalConf?.portalDescription || project.description || '提供一站式业务与数据交互支持服务。';
            const category = portalConf?.category || 'frontend';
            const isRunning = project.process.status === 'running';
            const effectivePort = project.port || project.process.port;
            const effectiveUrl = portalConf?.externalUrl || (effectivePort ? `http://localhost:${effectivePort}` : undefined);
            const docUrl = portalConf?.docUrl;
            const badge = portalConf?.customBadge || (project.framework || project.ecosystem);
            const theme = getCategoryTheme(category);
            const isFav = userFavorites.has(project.id);
            const isCopied = copiedId === project.id;
            const displayVersion = project.version?.replace(/^v/i, '');
            // Server-recorded visits and likes for this project entry.
            const projectStats = interactionFor('PROJECT', project.id);
            
            const isBeingDragged = draggedProjectId === project.id;
            const isDragTarget = dragOverProjectId === project.id && !isBeingDragged;

            return (
              <div
                key={project.id}
                draggable={true}
                onDragStart={(e) => handleDragStart(e, project.id)}
                onDragOver={(e) => handleDragOver(e, project.id)}
                onDrop={(e) => handleDrop(e, project.id)}
                onDragEnd={handleDragEnd}
                onClick={() => handleOpenApp(project)}
                className={`group cursor-pointer relative bg-slate-900/80 border rounded-3xl p-6 shadow-md transition-all duration-300 flex flex-col justify-between select-none ${
                  isBeingDragged
                    ? 'opacity-35 scale-[0.97] border-dashed border-indigo-500 shadow-none bg-indigo-950/20'
                    : isDragTarget
                    ? 'ring-2 ring-indigo-500/80 border-indigo-500 bg-indigo-950/40 scale-[1.02] shadow-xl'
                    : `border-slate-800 hover:border-slate-700 ${theme.accentHover} hover:shadow-xl`
                }`}
              >
                {/* Drag target indicator line on top if hovered */}
                {isDragTarget && (
                  <div className="absolute -top-1.5 left-6 right-6 h-1 bg-gradient-to-r from-indigo-500 to-purple-500 rounded-full shadow-lg animate-pulse" />
                )}

                {/* Card Top / Header */}
                <div className="space-y-3.5">
                  
                  <div className="flex items-start justify-between gap-2.5">
                    
                    {/* App Visual Identity & Scaled Hover Icon */}
                    <div className="flex items-center gap-3">
                      
                      {/* Drag Grip Handle */}
                      <div 
                        className="cursor-grab active:cursor-grabbing text-slate-600 group-hover:text-slate-400 hover:!text-indigo-400 p-1 rounded-md transition-colors shrink-0"
                        title="按住拖拽调整卡片顺序"
                        onClick={(e) => e.stopPropagation()}
                      >
                        <GripVertical className="w-4 h-4" />
                      </div>

                      {/* App Icon with friendly hover animation, version micro-badge & real-time running status bubble */}
                      <div className="relative shrink-0">
                        <div className={`p-3.5 rounded-2xl border ${theme.avatarBg} shadow-inner transition-all duration-300 ease-out group-hover:scale-110 group-hover:rotate-2 group-hover:shadow-md overflow-hidden`}>
                          <div className="transform transition-transform duration-300 ease-out group-hover:scale-110">
                            {getCategoryIcon(category)}
                          </div>
                        </div>

                        {/* Professional Console Micro Version Badge directly on App Icon */}
                        {displayVersion ? (
                          <div 
                            className="absolute -top-2 -right-2 z-10 pointer-events-none"
                            title={`应用版本: v${displayVersion}`}
                          >
                            <span className="inline-flex items-center px-1.5 py-0.5 rounded-md text-[9px] font-mono font-bold tracking-tight bg-slate-950/95 text-indigo-300 border border-indigo-500/40 shadow-sm backdrop-blur-sm group-hover:border-indigo-400 group-hover:bg-indigo-950 group-hover:text-indigo-200 transition-all">
                              v{displayVersion}
                            </span>
                          </div>
                        ) : null}

                        {/* Real-time status bubble / breathing light directly on the app icon */}
                        <div 
                          className="absolute -bottom-1 -right-1 flex items-center justify-center pointer-events-none"
                          title={
                            isRunning
                              ? effectivePort
                                ? `运行中 (端口 :${effectivePort})`
                                : '运行中（未上报端口）'
                              : '未启动 / 待命中'
                          }
                        >
                          {isRunning ? (
                            <div className="relative flex items-center justify-center">
                              {/* Pulsing breathing ring */}
                              <span className="animate-ping absolute inline-flex h-3.5 w-3.5 rounded-full bg-emerald-400 opacity-75"></span>
                              {/* Soft glow */}
                              <span className="absolute inline-flex h-4 w-4 rounded-full bg-emerald-500/30 blur-[1px]"></span>
                              {/* Solid center emerald dot with crisp border */}
                              <span className="relative inline-flex rounded-full h-3 w-3 bg-emerald-500 border-2 border-slate-900 shadow-sm"></span>
                            </div>
                          ) : (
                            <div className="relative flex items-center justify-center">
                              {/* Stopped / idle subtle gray dot */}
                              <span className="inline-flex rounded-full h-2.5 w-2.5 bg-slate-500/80 border-2 border-slate-900 shadow-sm"></span>
                            </div>
                          )}
                        </div>
                      </div>

                      <div className="min-w-0">
                        <div className="flex items-center gap-2">
                          <h3 
                            className="text-base font-bold text-white group-hover:text-indigo-400 transition-colors truncate max-w-[155px]" 
                            title={title}
                          >
                            {title}
                          </h3>
                        </div>
                        <div className="flex flex-wrap items-center gap-2 mt-1">
                          {badge && (
                            <span className={`px-2 py-0.5 text-[10px] font-medium rounded-full border ${theme.badge} shrink-0`}>
                              {badge}
                            </span>
                          )}
                          {effectivePort && (
                            <span className="text-[10px] font-mono text-slate-400 bg-slate-800/70 px-1.5 py-0.5 rounded border border-slate-700/50">
                              :{effectivePort}
                            </span>
                          )}
                          {projectStats && projectStats.visitCount > 0 ? (
                            <span
                              className="text-[10px] font-mono text-slate-400 bg-slate-800/70 px-1.5 py-0.5 rounded border border-slate-700/50"
                              title={`累计访问 ${projectStats.visitCount} 次，其中我访问 ${projectStats.myVisitCount} 次`}
                            >
                              {projectStats.visitCount} 次访问
                            </span>
                          ) : null}
                        </div>
                      </div>
                    </div>

                    {/* Quick Like, Favorite Star & Status Pill */}
                    <div className="flex items-center gap-1.5 shrink-0">
                      <LikeButton
                        likedByMe={projectStats?.likedByMe ?? false}
                        likeCount={projectStats?.likeCount ?? 0}
                        onToggle={(liked) => onToggleLike?.('PROJECT', project.id, liked)}
                      />

                      <button
                        onClick={(e) => toggleFavorite(project.id, e)}
                        className="p-1.5 text-slate-400 hover:text-amber-400 hover:bg-slate-800/80 rounded-xl transition-colors"
                        title={isFav ? "取消收藏" : "加入常用应用"}
                      >
                        <Star className={`w-4 h-4 ${isFav ? 'fill-amber-400 text-amber-400' : ''}`} />
                      </button>

                      {/* Online/Ready Indicator */}
                      <span className={`inline-flex items-center gap-1 px-2 py-0.5 rounded-full text-[10px] font-mono border ${
                        isRunning
                          ? 'bg-emerald-500/10 text-emerald-400 border-emerald-500/20'
                          : 'bg-slate-800 text-slate-400 border-slate-700/60'
                      }`}>
                        <span className={`w-1.5 h-1.5 rounded-full ${isRunning ? 'bg-emerald-400 animate-pulse' : 'bg-slate-500'}`}></span>
                        <span>{isRunning ? '就绪' : '离线'}</span>
                      </span>
                    </div>

                  </div>

                  {/* Plain, Friendly Description */}
                  <p className="text-xs text-slate-300/90 leading-relaxed line-clamp-2 h-9">
                    {desc}
                  </p>

                  {/* Quick Access URL Pill */}
                  <div 
                    onClick={(e) => e.stopPropagation()} 
                    className="flex items-center justify-between bg-slate-950/70 border border-slate-800/80 rounded-xl px-3 py-2 text-xs font-mono text-slate-400"
                  >
                    <div className="flex items-center gap-2 overflow-hidden truncate">
                      <Globe className="w-3.5 h-3.5 text-slate-400 shrink-0" />
                      <span className="truncate text-slate-300 select-all">
                        {effectiveUrl || (effectivePort ? `本地端口 :${effectivePort}` : '未配置访问地址')}
                      </span>
                    </div>

                    {effectiveUrl && (
                      <button
                        onClick={(e) => handleCopyLink(effectiveUrl, project.id, e)}
                        className="p-1 hover:bg-slate-800 text-slate-400 hover:text-white rounded-lg transition-colors shrink-0 ml-2"
                        title="复制访问链接"
                      >
                        {isCopied ? (
                          <span className="flex items-center gap-1 text-[10px] text-emerald-400 font-sans">
                            <Check className="w-3 h-3" /> 已复制
                          </span>
                        ) : (
                          <Copy className="w-3.5 h-3.5" />
                        )}
                      </button>
                    )}
                  </div>

                </div>

                {/* Card Bottom / User Friendly Actions (NO script runner/stop process) */}
                <div className="pt-4 border-t border-slate-800/80 mt-4 space-y-2.5">
                  
                  {/* Primary Enter Action */}
                  <button
                    onClick={(e) => {
                      e.stopPropagation();
                      handleOpenApp(project);
                    }}
                    className={`w-full flex items-center justify-center gap-2 py-2.5 px-4 rounded-xl text-xs font-bold shadow-md hover:shadow-lg transition-all ${theme.enterBtn}`}
                    title="在 AppHub 内置窗口中直接进入并体验应用"
                  >
                    <span>进入应用</span>
                    <ArrowUpRight className="w-4 h-4" />
                  </button>

                  {/* Secondary Clean User Links: Open in New Tab & User Manual */}
                  <div className="flex items-center justify-between text-xs text-slate-400 pt-0.5">
                    {docUrl ? (
                      <a
                        href={docUrl}
                        target="_blank"
                        rel="noreferrer"
                        onClick={(e) => e.stopPropagation()}
                        className="flex items-center gap-1.5 text-slate-400 hover:text-indigo-400 transition-colors"
                        title="查看应用使用文档或说明手册"
                      >
                        <BookOpen className="w-3.5 h-3.5" />
                        <span>使用文档</span>
                      </a>
                    ) : (
                      <span className="flex items-center gap-1.5 text-slate-400 text-[11px]">
                        <Info className="w-3.5 h-3.5" />
                        <span>免安装即点即用</span>
                      </span>
                    )}

                    {effectiveUrl && (
                      <a
                        href={effectiveUrl}
                        target="_blank"
                        rel="noreferrer"
                        onClick={(e) => {
                          e.stopPropagation();
                          onRecordVisit?.('PROJECT', project.id);
                        }}
                        className="flex items-center gap-1.5 text-slate-400 hover:text-white transition-colors"
                        title="在浏览器新窗口直接打开应用"
                      >
                        <span>新窗口打开</span>
                        <ExternalLink className="w-3 h-3" />
                      </a>
                    )}
                  </div>

                </div>

              </div>
            );
          })}
        </div>
      )}

      {/* Helpful Portal User Guide Callout */}
      <div className="bg-slate-900/50 border border-slate-800/80 rounded-2xl p-4 flex flex-col sm:flex-row items-start sm:items-center justify-between gap-3 text-xs text-slate-400">
        <div className="flex items-center gap-2.5">
          <div className="p-2 bg-indigo-500/10 text-indigo-400 rounded-xl">
            <HelpCircle className="w-4 h-4" />
          </div>
          <div>
            <span className="font-semibold text-slate-300">使用提示：</span>
            <span>
              点击项目应用卡片可在安全视窗内体验，手工登记的应用将在新窗口打开；每次真实访问与点赞都会持久化记录，
              并在上方「常用工作流与访问记录」中汇总展示。
            </span>
          </div>
        </div>
      </div>

    </div>
  );
};
