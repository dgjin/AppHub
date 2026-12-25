import React, { useState, useEffect, useCallback, useRef, useSyncExternalStore } from 'react';
import { 
  Search, 
  FolderGit2, 
  RefreshCw, 
  CheckCircle2, 
  AlertCircle, 
  Star,
  PlusCircle
} from 'lucide-react';
import { Project, PortalConfig } from './types';
import { api, type CustomAppWriteInput, type DeployInput, type PortalInput, iconUploadContentType } from './api/endpoints';
import type { CustomApp, PortalInteraction, TargetKind } from './api/types';
import { toPortalConfig, toProject } from './api/adapters';
import { describeError, entityTag, isApiError } from './api/client';
import { createLatestGuard, isWriteConflict } from './api/draftGuard';
import { submitRegisteredScript } from './api/scriptRun';
import { getSessionSnapshot, initSession, logout, subscribeSession } from './api/session';
import { LoginView } from './components/LoginView';
import { Navbar, MainViewTab } from './components/Navbar';
import { StatsOverview } from './components/StatsOverview';
import { ProjectCard } from './components/ProjectCard';
import { ProjectTable } from './components/ProjectTable';
import { ProjectDetailModal } from './components/ProjectDetailModal';
import { TerminalDrawer } from './components/TerminalDrawer';
import { AiAssistantModal } from './components/AiAssistantModal';
import { PortalView } from './components/PortalView';
import { DeploymentManagerView } from './components/DeploymentManagerView';
import { AppWebPreviewModal } from './components/AppWebPreviewModal';
import { PortalConfigModal } from './components/PortalConfigModal';
import { CustomAppFormModal, type CustomAppFormValues } from './components/CustomAppFormModal';
import { SystemResourceWidget } from './components/SystemResourceWidget';
import { CleanCacheModal } from './components/CleanCacheModal';
import { ScanRootsModal } from './components/ScanRootsModal';

export default function App() {
  const session = useSyncExternalStore(subscribeSession, getSessionSnapshot);
  const isAuthenticated = session.status === 'authenticated';
  // Only ADMIN accounts see the hand-registration entries; the server re-checks on every write.
  const isAdmin = session.user?.globalRole === 'ADMIN';

  const [projects, setProjects] = useState<Project[]>([]);
  const [isLoading, setIsLoading] = useState<boolean>(true);
  const [viewMode, setViewMode] = useState<'grid' | 'table'>('grid');
  const [mainView, setMainView] = useState<MainViewTab>('portal');

  // Search & Filters
  const [searchQuery, setSearchQuery] = useState<string>('');
  const [selectedEcosystem, setSelectedEcosystem] = useState<string>('all');
  const [selectedStatus, setSelectedStatus] = useState<string>('all');
  const [onlyFavorites, setOnlyFavorites] = useState<boolean>(false);

  // Modals
  const [inspectProject, setInspectProject] = useState<Project | null>(null);
  const [inspectDefaultTab, setInspectDefaultTab] = useState<'overview' | 'scripts' | 'env' | 'logs' | 'terminal' | 'deploy'>('overview');
  const [isTerminalDrawerOpen, setIsTerminalDrawerOpen] = useState<boolean>(false);
  const [isAiModalOpen, setIsAiModalOpen] = useState<boolean>(false);
  // The job (if any) the AI panel attaches as server-derived context for the inspected project.
  const [aiContextJobId, setAiContextJobId] = useState<string | null>(null);
  const [isScanModalOpen, setIsScanModalOpen] = useState<boolean>(false);
  
  // Portal & Web Preview Modals
  const [previewWebProject, setPreviewWebProject] = useState<Project | null>(null);
  const [portalConfigProject, setPortalConfigProject] = useState<Project | null>(null);
  const [cleanCacheProject, setCleanCacheProject] = useState<Project | null>(null);

  // Hand-registered portal apps and the server-recorded visits/likes for the
  // targets the caller can see; both come from the /portal surface only.
  const [customApps, setCustomApps] = useState<CustomApp[]>([]);
  const [interactions, setInteractions] = useState<PortalInteraction[]>([]);
  // The hand-registration form: open state plus the entry being edited (null = register new).
  const [customAppForm, setCustomAppForm] = useState<{ isOpen: boolean; app: CustomApp | null }>({
    isOpen: false,
    app: null,
  });

  // Notification Toast
  const [toastMessage, setToastMessage] = useState<{ text: string; type: 'success' | 'info' | 'error' } | null>(null);

  const showToast = (text: string, type: 'success' | 'info' | 'error' = 'info') => {
    setToastMessage({ text, type });
    setTimeout(() => setToastMessage(null), 5000);
  };

  // Keep a ref of current inspectProject id to prevent continuous useCallback rebuilds
  const inspectProjectIdRef = useRef<string | null>(null);
  useEffect(() => {
    inspectProjectIdRef.current = inspectProject ? inspectProject.id : null;
  }, [inspectProject]);

  // Establish the /api/v1 session once; the render gate reacts to the store.
  useEffect(() => {
    initSession();
  }, []);

  // Out-of-order protection for the list poll: the 15s interval, a manual
  // refresh and the reloads that follow a save can overlap, so only the newest
  // round may apply its result - an older response is dropped instead of
  // overwriting newer state.
  const fetchGuardRef = useRef(createLatestGuard());

  // Fetch authorized projects plus their observed instances from the real API.
  // Returns the applied list (null when this round was superseded) so callers
  // that need the fresh record can read it back.
  const fetchData = useCallback(async (): Promise<Project[] | null> => {
    if (getSessionSnapshot().status !== 'authenticated') {
      return null;
    }
    const token = fetchGuardRef.current.next();
    try {
      const page = await api.projects.list({ size: 100, sort: 'name', direction: 'asc' });
      const adapted = await Promise.all(
        page.items.map(async (view) => {
          try {
            const instances = await api.projects.instances(view.id);
            return toProject(view, instances.items);
          } catch {
            // A failed instance read must not hide the project itself.
            return toProject(view);
          }
        })
      );
      if (!fetchGuardRef.current.isCurrent(token)) {
        return null; // a newer round already applied (or is about to)
      }
      setProjects(adapted);
      // keep inspectProject updated if open without triggering effect loop
      if (inspectProjectIdRef.current) {
        const matched = adapted.find((p: Project) => p.id === inspectProjectIdRef.current);
        if (matched) setInspectProject(matched);
      }
      return adapted;
    } catch (error) {
      if (fetchGuardRef.current.isCurrent(token)) {
        if (isApiError(error) && error.status === 401) {
          return null; // the session store flips and the gate shows the sign-in view
        }
        showToast(describeError(error), 'error');
      }
      return null;
    } finally {
      if (fetchGuardRef.current.isCurrent(token)) {
        setIsLoading(false);
      }
    }
  }, []);

  // Hand-registered apps and interaction aggregates have their own round token
  // so a slow portal read cannot apply over a newer one either. Returns the
  // applied app list (null when superseded) for conflict-recovery callers.
  const portalGuardRef = useRef(createLatestGuard());

  const fetchPortalData = useCallback(async (): Promise<CustomApp[] | null> => {
    if (getSessionSnapshot().status !== 'authenticated') {
      return null;
    }
    const token = portalGuardRef.current.next();
    try {
      const [apps, rows] = await Promise.all([
        api.portal.customApps.list(undefined, 0, 100),
        api.portal.interactions(),
      ]);
      if (!portalGuardRef.current.isCurrent(token)) {
        return null; // a newer round already applied (or is about to)
      }
      setCustomApps(apps.items);
      setInteractions(rows.items);
      return apps.items;
    } catch (error) {
      if (portalGuardRef.current.isCurrent(token)) {
        if (isApiError(error) && error.status === 401) {
          return null; // the session store flips and the gate shows the sign-in view
        }
        showToast(describeError(error), 'error');
      }
      return null;
    }
  }, []);

  useEffect(() => {
    if (!isAuthenticated) {
      return;
    }
    fetchData();
    fetchPortalData();
    // Observed status only; 15s polling instead of the legacy 3s fake stream.
    const interval = setInterval(() => {
      fetchData();
      fetchPortalData();
    }, 15000);
    return () => clearInterval(interval);
  }, [fetchData, fetchPortalData, isAuthenticated]);

  // One-Click Script Runner: resolve the pinned script version first, then submit
  // through the matching task endpoint. The server independently re-checks kind,
  // enabled state and sensitivity; the UI only routes, it never decides. The
  // same helper feeds the task console drawer.
  const handleRunScript = async (project: Project, scriptId: string) => {
    const outcome = await submitRegisteredScript(project, scriptId);
    if (outcome.result === 'refused') {
      showToast(outcome.reason, 'error');
      return;
    }
    showToast(
      `已提交「${outcome.accepted.scriptName}」（任务 ${outcome.accepted.jobId}，状态 ${outcome.accepted.status}）。`,
      'success',
    );
    fetchData();
  };

  // Runtime stop: the server resolves the instance's project and target from
  // the stored row and enqueues a stop job; the runner re-verifies the recorded
  // process identity before signalling, and only a confirmed stop is recorded
  // as STOPPED.
  const handleStopProcess = async (project: Project) => {
    const instanceId = project.process.instanceId;
    if (!instanceId) {
      showToast(`「${project.name}」当前没有可停止的运行实例。`, 'info');
      return;
    }
    try {
      const accepted = await api.instances.stop(instanceId);
      showToast(
        `已提交停止任务（实例 ${instanceId}，任务 ${accepted.jobId}，状态 ${accepted.status}）。`,
        'success',
      );
      fetchData();
    } catch (error) {
      showToast(describeError(error), 'error');
    }
  };

  // Version-pinned deployment for one registered target. The If-Match value is
  // the target's etag exactly as it was read, and each submission gets its own
  // Idempotency-Key; the runner executes build, switchover and health checks.
  // Returns null on acceptance, otherwise the failure text - the caller keeps
  // its draft on refusal and only refreshes the target baseline.
  const handleSubmitDeploy = async (
    project: Project,
    input: DeployInput,
    targetEtag: string,
  ): Promise<string | null> => {
    try {
      const accepted = await api.deployments.submit(project.id, input, targetEtag);
      showToast(
        `已提交发布任务（目标 ${input.targetId}，版本 ${input.version}，任务 ${accepted.jobId}，状态 ${accepted.status}）。`,
        'success',
      );
      return null;
    } catch (error) {
      const failure = describeError(error);
      showToast(failure, 'error');
      return failure;
    }
  };

  // Health check for a registered target: the server enqueues a real probe job
  // and the observed health is written by the runner, never by the UI.
  const handleHealthCheck = async (targetId: string) => {
    try {
      const accepted = await api.targets.healthCheck(targetId);
      showToast(`已提交健康检查（任务 ${accepted.jobId}，状态 ${accepted.status}）。`, 'success');
    } catch (error) {
      showToast(describeError(error), 'error');
    }
  };

  // Rollback names exactly one release of the selected target; If-Match is the
  // target etag as read. The server re-validates ownership and verification.
  // Returns null on acceptance, otherwise the failure text (draft kept by the caller).
  const handleRollback = async (
    targetId: string,
    releaseId: string,
    targetEtag: string,
  ): Promise<string | null> => {
    try {
      const accepted = await api.targets.rollback(targetId, releaseId, targetEtag);
      showToast(`已提交回滚任务（目标 ${targetId}，release ${releaseId}，任务 ${accepted.jobId}，状态 ${accepted.status}）。`, 'success');
      return null;
    } catch (error) {
      const failure = describeError(error);
      showToast(failure, 'error');
      return failure;
    }
  };

  // Portal edits are aggregate writes: the body version and the If-Match value
  // both come from the portal as it was read, so a stale editor is refused.
  // Returns null on acceptance, otherwise the failure text (draft kept).
  const handleSavePortalConfig = async (project: Project, config: PortalConfig): Promise<string | null> => {
    const version = project.portalConfig?.version ?? 0;
    const input: PortalInput = {
      title: (config.portalTitle || project.name).trim(),
      description: config.portalDescription?.trim() || null,
      category: config.category ?? null,
      iconType: project.portalConfig?.iconType ?? null,
      externalUrl: config.externalUrl?.trim() || null,
      docUrl: config.docUrl?.trim() || null,
      published: Boolean(config.isPublished),
      badge: config.customBadge?.trim() || null,
      version,
    };
    try {
      await api.projects.savePortal(project.id, input, entityTag(version));
      showToast(`已更新「${project.name}」的门户入口配置。`, 'success');
      await fetchData();
      return null;
    } catch (error) {
      const failure = describeError(error);
      showToast(failure, 'error');
      return failure;
    }
  };

  // Explicit reload of one portal record, used by the modal after a refused
  // (stale) write: re-reads GET /portal and refreshes the snapshot it edits, so
  // the next submit carries the current version instead of guessing.
  const handleReloadPortalConfig = async (project: Project): Promise<string | null> => {
    try {
      const view = await api.projects.portal(project.id);
      setPortalConfigProject({ ...project, portalConfig: toPortalConfig(view) });
      return null;
    } catch (error) {
      const failure = describeError(error);
      showToast(failure, 'error');
      return failure;
    }
  };

  // Favorite toggle
  const handleToggleFavorite = async (project: Project) => {
    try {
      await api.projects.setFavorite(project.id, !project.isFavorite);
      fetchData();
    } catch (error) {
      showToast(describeError(error), 'error');
    }
  };

  // One real visit row per opened app; the server is the only counter, and the
  // refetch is how the portal learns the new numbers.
  const handleRecordVisit = async (targetKind: TargetKind, targetId: string) => {
    try {
      if (targetKind === 'PROJECT') {
        await api.portal.recordProjectVisit(targetId);
      } else {
        await api.portal.recordCustomAppVisit(targetId);
      }
      await fetchPortalData();
    } catch (error) {
      // A visit for a target that just vanished is not worth interrupting the user.
      if (!(isApiError(error) && error.status === 404)) {
        showToast(describeError(error), 'error');
      }
    }
  };

  // Idempotent like assignment; the response is the authoritative post-operation
  // state, merged locally so the clicked card repaints before the next poll.
  const handleToggleLike = async (targetKind: TargetKind, targetId: string, liked: boolean) => {
    try {
      const state = targetKind === 'PROJECT'
        ? await api.portal.setProjectLike(targetId, liked)
        : await api.portal.setCustomAppLike(targetId, liked);
      setInteractions((current) => {
        const key = `${state.targetKind}:${state.targetId}`;
        const index = current.findIndex((row) => `${row.targetKind}:${row.targetId}` === key);
        if (index === -1) {
          return [...current, {
            targetKind: state.targetKind,
            targetId: state.targetId,
            likeCount: state.likeCount,
            likedByMe: state.likedByMe,
            visitCount: 0,
            myVisitCount: 0,
            myLastVisitedAt: null,
          }];
        }
        const next = [...current];
        next[index] = { ...next[index], likeCount: state.likeCount, likedByMe: state.likedByMe };
        return next;
      });
    } catch (error) {
      showToast(describeError(error), 'error');
    }
  };

  // Register/edit one hand-registered portal app. The metadata body never
  // declares UPLOAD (the contract only produces it through the icon endpoint),
  // so a picked icon is uploaded as a second, version-checked write after the
  // record write is accepted. Returns null on acceptance, otherwise the failure
  // text the form shows inline while keeping the draft.
  const handleSubmitCustomApp = async (
    values: CustomAppFormValues,
    iconFile: File | null,
  ): Promise<string | null> => {
    const editing = customAppForm.app;
    const input: CustomAppWriteInput = {
      name: values.name,
      description: values.description,
      url: values.url,
      category: values.category,
    };
    if (values.iconMode === 'URL') {
      input.iconType = 'URL';
      input.iconUrl = values.iconUrl;
    } else if (values.iconMode === 'AUTO' && editing) {
      // An explicit AUTO clears a stored upload; on create AUTO is the default.
      input.iconType = 'AUTO';
    }
    // UPLOAD metadata writes omit the icon fields entirely: keeping the current
    // icon on update, defaulting to AUTO on create before the byte write.

    // A refused icon upload must not read as a failed save (the record write is
    // already committed) and must not keep the draft, or a retry would write twice.
    const uploadPickedIcon = async (appId: string, record: CustomApp, etag: string | null): Promise<void> => {
      if (!iconFile) return;
      const contentType = iconUploadContentType(iconFile);
      if (!contentType) {
        showToast('图标文件不是受支持的图片类型；条目已保存，但未上传图标。', 'error');
        return;
      }
      try {
        await api.portal.customApps.uploadIcon(appId, iconFile, contentType, etag ?? entityTag(record.version));
      } catch (error) {
        showToast(`条目已保存，但图标上传被拒绝：${describeError(error)}`, 'error');
      }
    };

    try {
      if (editing) {
        const saved = await api.portal.customApps.update(
          editing.id, input, editing.version, entityTag(editing.version),
        );
        await uploadPickedIcon(editing.id, saved.body, saved.etag);
        showToast(`已更新门户应用「${values.name}」。`, 'success');
      } else {
        const created = await api.portal.customApps.create(input);
        await uploadPickedIcon(created.body.id, created.body, created.etag);
        showToast(`已登记门户应用「${values.name}」，已在应用门户中展示。`, 'success');
      }
      await fetchPortalData();
      return null;
    } catch (error) {
      const failure = describeError(error);
      showToast(failure, 'error');
      if (isWriteConflict(error)) {
        // Refresh the shared list so reopening the form edits the current version.
        await fetchPortalData();
      }
      return failure;
    }
  };

  // Physical delete of one hand-registered entry (its visit and like rows are
  // cascaded by the server). If-Match is the version exactly as it was read.
  // Returns null on acceptance, otherwise the failure text.
  const handleDeleteCustomApp = async (app: CustomApp): Promise<string | null> => {
    try {
      await api.portal.customApps.remove(app.id, entityTag(app.version));
      showToast(`已删除门户应用「${app.name}」，其访问与点赞明细已级联清理。`, 'success');
      await fetchPortalData();
      return null;
    } catch (error) {
      const failure = describeError(error);
      showToast(failure, 'error');
      return failure;
    }
  };

  // Tags save: If-Match is the project aggregate version as read. On a
  // concurrent-edit refusal (409/412) the project baseline is refreshed so the
  // editor's conflict notice can offer the server value; the returned failure
  // text is shown inline by the caller, whose draft is never cleared for it.
  const handleSaveTags = async (project: Project, tags: string[]): Promise<string | null> => {
    try {
      await api.projects.setTags(project.id, tags, entityTag(project.editVersion ?? 0));
      showToast('项目标签已更新。', 'success');
      await fetchData();
      return null;
    } catch (error) {
      const failure = describeError(error);
      showToast(failure, 'error');
      if (isWriteConflict(error)) {
        await fetchData(); // refresh the baseline; the editor keeps the draft
      }
      return failure;
    }
  };

  // Clean project cache: plan freeze + single consumption are real endpoints;
  // execution is not yet implemented by this runner stage (see handleCleanupConfirmed).
  const handleOpenCleanCache = (project: Project) => {
    setCleanCacheProject(project);
  };

  const handleCleanupConfirmed = (result: { jobId: string; status: string }) => {
    showToast(
      `清理计划已确认（任务 ${result.jobId}，状态 ${result.status}）。注意：本阶段 Runner 未实现 CLEANUP 执行，任务会以 UNKNOWN / RUNNER_TYPE_UNSUPPORTED 冻结，不会删除任何文件。`,
      'info',
    );
  };

  const handleLogout = async () => {
    try {
      await logout();
    } catch (error) {
      showToast(describeError(error), 'error');
    }
  };

  // Filtered projects
  const filteredProjects = projects.filter(p => {
    const matchesSearch = searchQuery === '' || 
      p.name.toLowerCase().includes(searchQuery.toLowerCase()) ||
      p.path.toLowerCase().includes(searchQuery.toLowerCase()) ||
      p.tags.some(t => t.toLowerCase().includes(searchQuery.toLowerCase())) ||
      (p.framework && p.framework.toLowerCase().includes(searchQuery.toLowerCase()));

    const matchesEco = selectedEcosystem === 'all' || p.ecosystem === selectedEcosystem;
    const matchesStatus = selectedStatus === 'all' || 
      (selectedStatus === 'running' && p.process.status === 'running') ||
      (selectedStatus === 'idle' && p.process.status !== 'running');

    const matchesFav = !onlyFavorites || p.isFavorite;

    return matchesSearch && matchesEco && matchesStatus && matchesFav;
  });

  // Session gate: the /api/v1 session store decides between the loading state,
  // the sign-in view with real feedback, and the application itself.
  if (session.status === 'loading') {
    return (
      <div className="min-h-screen bg-slate-950 flex items-center justify-center">
        <div className="text-center space-y-3">
          <RefreshCw className="w-6 h-6 text-indigo-400 animate-spin mx-auto" />
          <p className="text-xs font-mono text-slate-400">正在建立 /api/v1 会话...</p>
        </div>
      </div>
    );
  }
  if (!isAuthenticated) {
    return <LoginView />;
  }

  return (
    <div className="min-h-screen bg-slate-950 text-slate-100 flex flex-col font-sans selection:bg-indigo-500 selection:text-white">
      
      {/* Toast Notification: must outrank the modal overlay (z-50), because the
          submissions it reports on (publish / rollback / health check / cleanup)
          start inside that modal; sharing a layer hid the only feedback channel. */}
      {toastMessage && (
        <div className={`fixed top-4 right-4 z-[60] px-4 py-2.5 rounded-xl shadow-xl text-xs font-mono font-medium border flex items-center gap-2 animate-in slide-in-from-top duration-200 ${
          toastMessage.type === 'success' 
            ? 'bg-emerald-950 text-emerald-300 border-emerald-500/50' 
            : toastMessage.type === 'error'
              ? 'bg-red-950 text-red-300 border-red-500/50'
              : 'bg-indigo-950 text-indigo-300 border-indigo-500/50'
        }`}>
          {toastMessage.type === 'success' ? <CheckCircle2 className="w-4 h-4 text-emerald-400" /> : <AlertCircle className="w-4 h-4" />}
          <span>{toastMessage.text}</span>
        </div>
      )}

      {/* Navbar with 3-Way Navigation: Portal, Projects, Deployments */}
      <Navbar
        user={session.user}
        onLogout={handleLogout}
        onRefresh={fetchData}
        onToggleTerminal={() => setIsTerminalDrawerOpen(!isTerminalDrawerOpen)}
        onToggleAi={() => setIsAiModalOpen(true)}
        onOpenScan={() => setIsScanModalOpen(true)}
        viewMode={viewMode}
        setViewMode={setViewMode}
        mainView={mainView}
        setMainView={setMainView}
        isLoading={isLoading}
      />

      {/* Main Container */}
      <main className="flex-1 max-w-7xl w-full mx-auto px-4 py-6 space-y-6">
        
        {/* VIEW 1: APPLICATION PORTAL */}
        {mainView === 'portal' && (
          <PortalView
            projects={projects}
            customApps={customApps}
            interactions={interactions}
            isAdmin={isAdmin}
            onOpenWebPreview={(proj) => setPreviewWebProject(proj)}
            onOpenDetail={(proj, tab) => {
              setInspectProject(proj);
              setInspectDefaultTab((tab as any) || 'overview');
            }}
            onToggleFavorite={handleToggleFavorite}
            onNavigateToProjects={() => setMainView('projects')}
            onToggleLike={handleToggleLike}
            onRecordVisit={handleRecordVisit}
            onAddCustomApp={() => setCustomAppForm({ isOpen: true, app: null })}
            onEditCustomApp={(app) => setCustomAppForm({ isOpen: true, app })}
          />
        )}

        {/* VIEW 2: DEPLOYMENT MANAGEMENT & PIPELINES */}
        {mainView === 'deployments' && (
          <DeploymentManagerView
            projects={projects}
            onSubmitDeploy={handleSubmitDeploy}
            onHealthCheck={handleHealthCheck}
            onRollback={handleRollback}
            onOpenWebPreview={(proj) => setPreviewWebProject(proj)}
            isLoading={isLoading}
          />
        )}

        {/* VIEW 3: PROJECTS MANAGEMENT (CODEBASE & SCRIPTS RUNNER) */}
        {mainView === 'projects' && (
          <div className="space-y-6">
            {/* Top Metric Cards */}
            <StatsOverview projects={projects} />

            {/* Real-time System Running & Host Resource Overview Widget */}
            <SystemResourceWidget
              projects={projects}
              onStopProcess={handleStopProcess}
              onCleanCache={handleOpenCleanCache}
              onOpenDetail={(proj, tab) => {
                setInspectProject(proj);
                setInspectDefaultTab((tab as any) || 'overview');
              }}
            />

            {/* Filter & Search Toolbar */}
            <div className="bg-slate-900/80 border border-slate-800 rounded-2xl p-4 shadow-sm space-y-3">
              <div className="flex flex-col md:flex-row items-center justify-between gap-3">
                
                {/* Search Input */}
                <div className="relative w-full md:w-80">
                  <Search className="w-4 h-4 text-slate-400 absolute left-3.5 top-1/2 -translate-y-1/2" />
                  <input
                    type="text"
                    value={searchQuery}
                    onChange={(e) => setSearchQuery(e.target.value)}
                    placeholder="搜索项目名称、路径、标签、框架..."
                    className="w-full pl-10 pr-4 py-2 bg-slate-950 border border-slate-700/80 rounded-xl text-xs text-white placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
                  />
                </div>

                {/* Ecosystem Pills */}
                <div className="flex items-center gap-1.5 overflow-x-auto w-full md:w-auto pb-1 md:pb-0">
                  {[
                    { id: 'all', label: '所有生态' },
                    { id: 'nodejs', label: 'Node.js' },
                    { id: 'python', label: 'Python' },
                    { id: 'go', label: 'Go' },
                    { id: 'rust', label: 'Rust' },
                    { id: 'docker', label: 'Docker' }
                  ].map((eco) => (
                    <button
                      key={eco.id}
                      onClick={() => setSelectedEcosystem(eco.id)}
                      className={`px-3 py-1.5 rounded-lg text-xs font-medium transition-all whitespace-nowrap ${
                        selectedEcosystem === eco.id
                          ? 'bg-indigo-600 text-white shadow-sm'
                          : 'bg-slate-800/80 text-slate-400 hover:text-slate-200 hover:bg-slate-700/80'
                      }`}
                    >
                      {eco.label}
                    </button>
                  ))}
                </div>

                {/* Secondary Status & Favorite Toggles */}
                <div className="flex items-center gap-2 w-full md:w-auto justify-end">
                  {/* ADMIN: register an already-published app by its access URL */}
                  {isAdmin && (
                    <button
                      onClick={() => setCustomAppForm({ isOpen: true, app: null })}
                      className="flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium bg-indigo-600 hover:bg-indigo-500 text-white transition-all shadow-sm shadow-indigo-600/20"
                      title="登记一个已发布的访问地址、说明与图标，保存后立即在应用门户中展示"
                    >
                      <PlusCircle className="w-3.5 h-3.5" />
                      <span>手工添加应用</span>
                    </button>
                  )}

                  <button
                    onClick={() => setOnlyFavorites(!onlyFavorites)}
                    className={`flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-medium border transition-all ${
                      onlyFavorites
                        ? 'bg-amber-500/20 text-amber-300 border-amber-500/50'
                        : 'bg-slate-800 text-slate-400 border-slate-700 hover:text-slate-200'
                    }`}
                  >
                    <Star className={`w-3.5 h-3.5 ${onlyFavorites ? 'fill-current text-amber-400' : ''}`} />
                    <span>收藏项目</span>
                  </button>

                  <select
                    value={selectedStatus}
                    onChange={(e) => setSelectedStatus(e.target.value)}
                    className="bg-slate-800 text-slate-300 text-xs border border-slate-700 rounded-lg px-2.5 py-1.5 focus:outline-none font-mono"
                  >
                    <option value="all">全部状态</option>
                    <option value="running">仅运行中</option>
                    <option value="idle">仅空闲/已停止</option>
                  </select>
                </div>

              </div>
            </div>

            {/* Project View (Grid vs Table) */}
            {isLoading && projects.length === 0 ? (
              <div className="text-center py-20 bg-slate-900/50 border border-slate-800 rounded-2xl">
                <RefreshCw className="w-8 h-8 text-indigo-400 animate-spin mx-auto mb-3" />
                <p className="text-sm font-mono text-slate-400">正在加载已授权的项目...</p>
              </div>
            ) : filteredProjects.length === 0 ? (
              <div className="text-center py-16 bg-slate-900/50 border border-slate-800 rounded-2xl p-6 space-y-3">
                <FolderGit2 className="w-10 h-10 text-slate-600 mx-auto" />
                <h3 className="text-base font-bold text-slate-300">未找到符合当前筛选条件的项目</h3>
                <p className="text-xs text-slate-400 max-w-md mx-auto">
                  当前账户可见的项目中没有匹配项。项目来源由已注册的根目录扫描决定（根目录注册在「系统管理」中，本界面暂不提供入口）。
                </p>
              </div>
            ) : viewMode === 'grid' ? (
              <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
                {filteredProjects.map((project) => (
                  <ProjectCard
                    key={project.id}
                    project={project}
                    onRunScript={handleRunScript}
                    onStopProcess={handleStopProcess}
                    onCleanCache={handleOpenCleanCache}
                    onInspectProject={(proj, tab) => {
                      setInspectProject(proj);
                      setInspectDefaultTab((tab as any) || 'overview');
                    }}
                    onToggleFavorite={handleToggleFavorite}
                    onOpenTerminal={(proj) => {
                      setInspectProject(proj);
                      setInspectDefaultTab('terminal');
                    }}
                  />
                ))}
              </div>
            ) : (
              <ProjectTable
                projects={filteredProjects}
                onRunScript={handleRunScript}
                onStopProcess={handleStopProcess}
                onCleanCache={handleOpenCleanCache}
                onInspectProject={(proj, tab) => {
                  setInspectProject(proj);
                  setInspectDefaultTab((tab as any) || 'overview');
                }}
                onToggleFavorite={handleToggleFavorite}
                onOpenTerminal={(proj) => {
                  setInspectProject(proj);
                  setInspectDefaultTab('terminal');
                }}
              />
            )}
          </div>
        )}

      </main>

      {/* Modals & Drawers */}
      {inspectProject && (
        <ProjectDetailModal
          project={inspectProject}
          defaultTab={inspectDefaultTab}
          onClose={() => setInspectProject(null)}
          onRunScript={handleRunScript}
          onStopProcess={handleStopProcess}
          onSaveTags={handleSaveTags}
          onCleanCache={handleOpenCleanCache}
          onAskAi={(jobId) => {
            setAiContextJobId(jobId);
            setIsAiModalOpen(true);
          }}
          onSubmitDeploy={handleSubmitDeploy}
          onHealthCheck={handleHealthCheck}
          onRollback={handleRollback}
          onOpenWebPreview={(proj) => setPreviewWebProject(proj)}
          onConfigurePortal={(proj) => setPortalConfigProject(proj)}
        />
      )}

      {/* Clean Cache / node_modules Modal */}
      <CleanCacheModal
        isOpen={Boolean(cleanCacheProject)}
        project={cleanCacheProject}
        onClose={() => setCleanCacheProject(null)}
        onConfirmed={handleCleanupConfirmed}
      />

      {/* Embedded Web Preview Modal */}
      <AppWebPreviewModal
        isOpen={Boolean(previewWebProject)}
        onClose={() => setPreviewWebProject(null)}
        project={previewWebProject}
      />

      {/* Portal Config Customization Modal */}
      <PortalConfigModal
        isOpen={Boolean(portalConfigProject)}
        onClose={() => setPortalConfigProject(null)}
        project={portalConfigProject}
        onSaveConfig={handleSavePortalConfig}
        onReload={handleReloadPortalConfig}
      />

      {/* Hand-Registered Portal App Form (ADMIN; register or edit one entry) */}
      <CustomAppFormModal
        isOpen={customAppForm.isOpen}
        onClose={() => setCustomAppForm({ isOpen: false, app: null })}
        app={customAppForm.app}
        onSubmit={handleSubmitCustomApp}
        onDelete={handleDeleteCustomApp}
      />

      <TerminalDrawer
        isOpen={isTerminalDrawerOpen}
        onClose={() => setIsTerminalDrawerOpen(false)}
        projects={projects}
        onSubmitted={() => {
          void fetchData();
        }}
      />

      <AiAssistantModal
        isOpen={isAiModalOpen}
        onClose={() => setIsAiModalOpen(false)}
        selectedProject={inspectProject}
        contextJobId={aiContextJobId}
      />

      {/* Root Registry & Scan Modal (ADMIN; states 403 verbatim) */}
      <ScanRootsModal
        isOpen={isScanModalOpen}
        onClose={() => setIsScanModalOpen(false)}
        onNotify={showToast}
      />

      {/* Footer */}
      <footer className="border-t border-slate-800/80 bg-slate-950 py-4 text-center text-xs text-slate-500 font-mono mt-12">
        AppHub &copy; 2026 &bull; 统一应用管理平台 &bull; 部署流水线 &bull; 统一应用门户 &bull; API: 同源 /api/v1
      </footer>

    </div>
  );
}

