/**
 * Project detail modal. Every panel below reads or writes the real /api/v1
 * backend; nothing is simulated:
 *
 * - README and ordinary configuration files (package.json, ...) go through
 *   /projects/{id}/files. Writes carry the If-Match read from the file view, so
 *   a stale editor is refused (412).
 * - `.env` is refused by the files API (403 SECRET_PATH_FORBIDDEN) by design; it
 *   is edited through the structured config-versions flow (ConfigVersionEditor),
 *   where secrets stay exact version references displayed as masks that can
 *   never be written back as values.
 * - Scripts submit registered script versions only; the server re-checks kind,
 *   enablement and sensitive category. The UI routes, it never decides.
 * - Logs are cursor-based chunk reads of one concrete job (/jobs/{id}/logs).
 *   The log source is one of the project's recent jobs (GET /jobs?projectId=)
 *   or the job attached to a selected observed instance.
 * - Deployments submit against a registered target (targetId + version label +
 *   pinned configVersionId); health checks and rollbacks are real target-scoped
 *   submissions. The append-only deploy/rollback history is read from
 *   /projects/{id}/deployments, and a sensitive submission (deploy, rollback)
 *   goes through an explicit two-step confirmation before it is sent.
 * - Members/capabilities go through /projects/{id}/members. Read and write are
 *   ADMIN-only on the server and a write carries the project version as If-Match;
 *   a non-admin sees the server's 403 verbatim instead of an empty roster. The
 *   PUT response ETag belongs to the member row, so the registry is reloaded
 *   after a save to pick up the bumped project version.
 *
 * The contract has no interactive shell endpoint, so the terminal tab states
 * that instead of pretending to execute commands.
 */

import React, { useCallback, useEffect, useRef, useState } from 'react';
import {
  X,
  Play,
  Square,
  FileText,
  Terminal,
  Code,
  Activity,
  Tag,
  Save,
  Folder,
  ExternalLink,
  Sparkles,
  GitBranch,
  RefreshCw,
  Rocket,
  RotateCcw,
  Globe,
  PackageX,
  ShieldCheck,
  Server,
  HeartPulse,
  Users,
  AlertTriangle,
  History,
} from 'lucide-react';
import type { Project } from '../types';
import { api, type DeployInput } from '../api/endpoints';
import type {
  Capability,
  ConfigVersionView,
  DeploymentView,
  FileView,
  InstanceView,
  JobView,
  MemberView,
  ProjectRole,
  TargetView,
} from '../api/types';
import { describeError, entityTag, isApiError } from '../api/client';
import { createLatestGuard, reconcileDraft } from '../api/draftGuard';
import { healthText, healthTone } from '../utils';
import { ConfigVersionEditor } from './ConfigVersionEditor';
import { DeploymentStatusBadge, JobStatusBadge, JobStatusPanel, formatUtc, jobTypeText } from './JobStatusPanel';

type TabKey = 'overview' | 'scripts' | 'env' | 'logs' | 'terminal' | 'deploy' | 'members';

interface MemberDraft {
  projectRole: ProjectRole;
  capabilities: Capability[];
}

const ALL_CAPABILITIES: Capability[] = [
  'SECRET_USE',
  'SECRET_MANAGE',
  'SECRET_REVEAL',
  'DEPLOY_NONPROD',
  'DEPLOY_PROD',
  'CLEANUP',
];

/**
 * Mirrors MemberService.requireCompatible: a VIEWER can hold no capability, an
 * OPERATOR only SECRET_USE and a MAINTAINER everything. Used to prune drafts on
 * a role change; the server still has the final say (409 on mismatch).
 */
const CAPABILITIES_BY_ROLE: Record<ProjectRole, Capability[]> = {
  VIEWER: [],
  OPERATOR: ['SECRET_USE'],
  MAINTAINER: ALL_CAPABILITIES,
};

const CAPABILITY_LABELS: Record<Capability, string> = {
  SECRET_USE: '使用秘密',
  SECRET_MANAGE: '管理秘密',
  SECRET_REVEAL: '查看秘密',
  DEPLOY_NONPROD: '发布（非生产）',
  DEPLOY_PROD: '发布（生产）',
  CLEANUP: '清理',
};

interface ProjectDetailModalProps {
  project: Project | null;
  defaultTab?: TabKey;
  onClose: () => void;
  onRunScript: (project: Project, scriptId: string) => void;
  onStopProcess: (project: Project) => void;
  /** Resolves to null on acceptance, otherwise the failure text shown inline. */
  onSaveTags: (project: Project, tags: string[]) => Promise<string | null>;
  onCleanCache?: (project: Project) => void;
  /** Opens the AI panel for this project, attaching the currently selected job (if any). */
  onAskAi: (jobId: string | null) => void;
  /** Resolves to null on acceptance, otherwise the failure text shown inline. */
  onSubmitDeploy: (project: Project, input: DeployInput, targetEtag: string) => Promise<string | null>;
  onHealthCheck: (targetId: string) => Promise<void>;
  /** Resolves to null on acceptance, otherwise the failure text shown inline. */
  onRollback: (targetId: string, releaseId: string, targetEtag: string) => Promise<string | null>;
  onOpenWebPreview?: (project: Project) => void;
  /** Opens the portal-config editor for this project when wired by the App. */
  onConfigurePortal?: (project: Project) => void;
}

const CONFIG_FILES = ['.env', 'package.json', 'requirements.txt', 'Dockerfile', 'pyproject.toml', 'Cargo.toml'];
/**
 * GET /config-versions is scoped to one root-relative path (required query
 * parameter); `.env` is the canonical structured-config path in the contract.
 */
const DEFAULT_CONFIG_PATH = '.env';
/** Mirrors the server wire policy for rollback/release identifiers. */
const RELEASE_ID_PATTERN = /^[1-9][0-9]{0,18}$/;
/** Mirrors the server wire policy for artifact version labels. */
const VERSION_LABEL_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;

function instanceTone(status: string): string {
  switch ((status ?? '').toUpperCase()) {
    case 'RUNNING':
      return 'text-emerald-300 bg-emerald-950/70 border-emerald-600/40';
    case 'STARTING':
    case 'STOPPING':
      return 'text-amber-300 bg-amber-950/70 border-amber-600/40';
    case 'FAILED':
    case 'UNKNOWN':
      return 'text-rose-300 bg-rose-950/70 border-rose-600/40';
    default:
      return 'text-slate-300 bg-slate-900 border-slate-700';
  }
}

// Deployment status and instant formatting helpers are shared with the task
// console (see JobStatusPanel) so both panels render identical semantics.

export const ProjectDetailModal: React.FC<ProjectDetailModalProps> = ({
  project,
  defaultTab = 'overview',
  onClose,
  onRunScript,
  onStopProcess,
  onSaveTags,
  onCleanCache,
  onAskAi,
  onSubmitDeploy,
  onHealthCheck,
  onRollback,
  onOpenWebPreview,
  onConfigurePortal,
}) => {
  const projectId = project?.id ?? null;
  const tagsJoined = project ? project.tags.join(', ') : '';

  const [activeTab, setActiveTab] = useState<TabKey>(defaultTab);

  // Tags editing
  const [tagsInput, setTagsInput] = useState<string>('');
  const [isEditingTags, setIsEditingTags] = useState<boolean>(false);

  // Observed instances (overview + logs source)
  const [instances, setInstances] = useState<InstanceView[] | null>(null);
  const [instancesError, setInstancesError] = useState<string | null>(null);

  // README
  const [readme, setReadme] = useState<string>('');
  const [readmeState, setReadmeState] = useState<'loading' | 'ready' | 'missing' | 'error'>('loading');

  // Config file editor
  const [selectedFile, setSelectedFile] = useState<string>(CONFIG_FILES[0]);
  const [file, setFile] = useState<FileView | null>(null);
  const [draftContent, setDraftContent] = useState<string>('');
  const [fileError, setFileError] = useState<string | null>(null);
  const [fileMessage, setFileMessage] = useState<string | null>(null);
  const [isLoadingFile, setIsLoadingFile] = useState<boolean>(false);
  const [isSavingFile, setIsSavingFile] = useState<boolean>(false);

  // Logs (chunked read of one job, cursor continuation)
  const [selectedInstanceId, setSelectedInstanceId] = useState<string | null>(null);
  const [logText, setLogText] = useState<string>('');
  const [logState, setLogState] = useState<'idle' | 'loading' | 'streaming' | 'done' | 'error'>('idle');
  const [logError, setLogError] = useState<string | null>(null);
  const [logRefreshKey, setLogRefreshKey] = useState<number>(0);
  const cursorRef = useRef<string | null>(null);
  const logEndRef = useRef<HTMLDivElement>(null);

  // Recent jobs of this project (server list; the log tab can pin one as its source).
  const [recentJobs, setRecentJobs] = useState<JobView[] | null>(null);
  const [recentJobsError, setRecentJobsError] = useState<string | null>(null);
  const [isLoadingJobs, setIsLoadingJobs] = useState<boolean>(false);
  const [pinnedJobId, setPinnedJobId] = useState<string | null>(null);

  // Deployment targets and submission form
  const [targets, setTargets] = useState<TargetView[] | null>(null);
  const [targetsError, setTargetsError] = useState<string | null>(null);
  const [configVersions, setConfigVersions] = useState<ConfigVersionView[]>([]);
  const [configPath, setConfigPath] = useState<string>(DEFAULT_CONFIG_PATH);
  const [configPathInput, setConfigPathInput] = useState<string>(DEFAULT_CONFIG_PATH);
  const [configMissingPath, setConfigMissingPath] = useState<string | null>(null);
  const [isLoadingConfigs, setIsLoadingConfigs] = useState<boolean>(false);
  const [deployTargetId, setDeployTargetId] = useState<string>('');
  const [deployVersion, setDeployVersion] = useState<string>('');
  const [deployConfigId, setDeployConfigId] = useState<string>('');
  const [isSubmittingDeploy, setIsSubmittingDeploy] = useState<boolean>(false);
  const [busyTargetId, setBusyTargetId] = useState<string | null>(null);
  const [rollbackInputs, setRollbackInputs] = useState<Record<string, string>>({});

  // Append-only deploy/rollback history read from the server (no optimistic rows).
  const [deployments, setDeployments] = useState<DeploymentView[] | null>(null);
  const [deploymentsError, setDeploymentsError] = useState<string | null>(null);
  const [isLoadingDeployments, setIsLoadingDeployments] = useState<boolean>(false);
  // Two-step confirmation for sensitive submissions: nothing is sent until the
  // second explicit confirm of the exact payload shown.
  const [confirmingDeploy, setConfirmingDeploy] = useState<boolean>(false);
  const [confirmingRollbackTargetId, setConfirmingRollbackTargetId] = useState<string | null>(null);

  // Members roster (ADMIN-only read/write; ifMatch is the project version ETag)
  const [members, setMembers] = useState<{ items: MemberView[]; ifMatch: string } | null>(null);
  const [membersError, setMembersError] = useState<string | null>(null);
  const [membersForbidden, setMembersForbidden] = useState<boolean>(false);
  const [isLoadingMembers, setIsLoadingMembers] = useState<boolean>(false);
  const [memberDrafts, setMemberDrafts] = useState<Record<string, MemberDraft>>({});
  const [busyMemberId, setBusyMemberId] = useState<string | null>(null);

  // Tags editor: failure/conflict notices, the saving flag and the baseline the
  // draft is reconciled against (a dirty draft is never silently replaced).
  const [tagsError, setTagsError] = useState<string | null>(null);
  const [tagsNotice, setTagsNotice] = useState<string | null>(null);
  const [isSavingTags, setIsSavingTags] = useState<boolean>(false);
  const tagsServerJoinedRef = useRef<string>(tagsJoined);
  const tagsProjectIdRef = useRef<string | null>(projectId);

  // Deploy/rollback submission feedback stays separate from list-load errors so
  // the reload that follows a refusal cannot wash away the message to read.
  const [deployActionError, setDeployActionError] = useState<string | null>(null);

  // Latest-response guards: one per overlapping loader. A response that is no
  // longer the newest (slow poll, previous tab, previous project) is dropped
  // instead of being applied over newer state.
  const instancesGuardRef = useRef(createLatestGuard());
  const readmeGuardRef = useRef(createLatestGuard());
  const guardFileRef = useRef(createLatestGuard());
  const deployGuardRef = useRef(createLatestGuard());
  const recentJobsGuardRef = useRef(createLatestGuard());
  const deploymentsGuardRef = useRef(createLatestGuard());
  const membersGuardRef = useRef(createLatestGuard());

  const loadInstances = useCallback(async () => {
    if (!projectId) return;
    const guard = instancesGuardRef.current;
    const token = guard.next();
    setInstancesError(null);
    try {
      const page = await api.projects.instances(projectId, 0, 50);
      if (!guard.isCurrent(token)) return;
      setInstances(page.items);
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setInstancesError(describeError(error));
    }
  }, [projectId]);

  const fetchReadme = useCallback(async () => {
    if (!projectId) return;
    const guard = readmeGuardRef.current;
    const token = guard.next();
    setReadmeState('loading');
    try {
      const view = await api.files.read(projectId, 'README.md');
      if (!guard.isCurrent(token)) return;
      setReadme(view.content);
      setReadmeState('ready');
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      if (isApiError(error) && error.status === 404) {
        setReadme('');
        setReadmeState('missing');
      } else {
        setReadme(describeError(error));
        setReadmeState('error');
      }
    }
  }, [projectId]);

  const fetchConfigFile = useCallback(async (relativePath: string) => {
    if (!projectId) return;
    const guard = guardFileRef.current;
    const token = guard.next();
    setIsLoadingFile(true);
    setFileError(null);
    setFileMessage(null);
    setFile(null);
    try {
      const view = await api.files.read(projectId, relativePath);
      if (!guard.isCurrent(token)) return;
      setFile(view);
      setDraftContent(view.content);
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setFileError(describeError(error));
    } finally {
      if (guard.isCurrent(token)) setIsLoadingFile(false);
    }
  }, [projectId]);

  const loadDeployData = useCallback(async () => {
    if (!projectId) return;
    const guard = deployGuardRef.current;
    const token = guard.next();
    setTargetsError(null);
    let targetItems: TargetView[];
    try {
      targetItems = (await api.projects.targets(projectId)).items;
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setTargets(null);
      setTargetsError(describeError(error));
      return;
    }
    if (!guard.isCurrent(token)) return;
    setTargets(targetItems);
    setDeployTargetId(prev => (prev && targetItems.some(t => t.id === prev) ? prev : (targetItems[0]?.id ?? '')));
    setConfigMissingPath(null);
    setIsLoadingConfigs(true);
    try {
      const page = await api.projects.configVersions(projectId, configPath, 0, 100);
      if (!guard.isCurrent(token)) return;
      setConfigVersions(page.items);
      setDeployConfigId(prev => (prev && page.items.some(c => c.id === prev) ? prev : (page.items[0]?.id ?? '')));
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setConfigVersions([]);
      setDeployConfigId('');
      if (isApiError(error) && error.code === 'CONFIG_NOT_FOUND') {
        // No config at that path is a legitimate state, not a failure: the
        // server answers 404 CONFIG_NOT_FOUND and the form says so.
        setConfigMissingPath(configPath);
      } else {
        setTargetsError(describeError(error));
      }
    } finally {
      if (guard.isCurrent(token)) setIsLoadingConfigs(false);
    }
  }, [projectId, configPath]);

  const loadMembers = useCallback(async () => {
    if (!projectId) return;
    const guard = membersGuardRef.current;
    const token = guard.next();
    setIsLoadingMembers(true);
    setMembersError(null);
    setMembersForbidden(false);
    try {
      const response = await api.projects.members(projectId);
      if (!guard.isCurrent(token)) return;
      setMembers({
        items: response.body.items,
        ifMatch: response.etag ?? entityTag(response.body.version),
      });
      setMemberDrafts(
        Object.fromEntries(
          response.body.items.map(m => [
            m.id,
            { projectRole: m.projectRole, capabilities: [...m.capabilities] },
          ]),
        ),
      );
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setMembers(null);
      setMemberDrafts({});
      if (isApiError(error) && error.status === 403) {
        setMembersForbidden(true);
      } else {
        setMembersError(describeError(error));
      }
    } finally {
      if (guard.isCurrent(token)) setIsLoadingMembers(false);
    }
  }, [projectId]);

  // Recent jobs: newest first, scoped to this project by the server (membership
  // is enforced there; a non-member never sees another project's work).
  const loadRecentJobs = useCallback(async () => {
    if (!projectId) return;
    const guard = recentJobsGuardRef.current;
    const token = guard.next();
    setIsLoadingJobs(true);
    setRecentJobsError(null);
    try {
      const page = await api.jobs.list({ projectId, size: 20, sort: 'id', direction: 'desc' });
      if (!guard.isCurrent(token)) return;
      setRecentJobs(page.items);
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setRecentJobs(null);
      setRecentJobsError(describeError(error));
    } finally {
      if (guard.isCurrent(token)) setIsLoadingJobs(false);
    }
  }, [projectId]);

  // Append-only deploy/rollback history; releases are embedded by the server.
  const loadDeployments = useCallback(async () => {
    if (!projectId) return;
    const guard = deploymentsGuardRef.current;
    const token = guard.next();
    setIsLoadingDeployments(true);
    setDeploymentsError(null);
    try {
      const page = await api.deployments.list(projectId, { size: 20 });
      if (!guard.isCurrent(token)) return;
      setDeployments(page.items);
    } catch (error) {
      if (!guard.isCurrent(token)) return;
      setDeployments(null);
      setDeploymentsError(describeError(error));
    } finally {
      if (guard.isCurrent(token)) setIsLoadingDeployments(false);
    }
  }, [projectId]);

  // Reset all per-project state when the modal switches project.
  useEffect(() => {
    setTagsInput(tagsJoined);
    setIsEditingTags(false);
    setTagsError(null);
    setTagsNotice(null);
    setIsSavingTags(false);
    tagsServerJoinedRef.current = tagsJoined;
    setReadme('');
    setReadmeState('loading');
    setSelectedFile(CONFIG_FILES[0]);
    setFile(null);
    setDraftContent('');
    setFileError(null);
    setFileMessage(null);
    setInstances(null);
    setInstancesError(null);
    setSelectedInstanceId(null);
    setLogText('');
    setLogState('idle');
    setLogError(null);
    setLogRefreshKey(0);
    cursorRef.current = null;
    setTargets(null);
    setTargetsError(null);
    setConfigVersions([]);
    setConfigPath(DEFAULT_CONFIG_PATH);
    setConfigPathInput(DEFAULT_CONFIG_PATH);
    setConfigMissingPath(null);
    setIsLoadingConfigs(false);
    setDeployTargetId('');
    setDeployVersion('');
    setDeployConfigId('');
    setRollbackInputs({});
    setDeployActionError(null);
    setRecentJobs(null);
    setRecentJobsError(null);
    setIsLoadingJobs(false);
    setPinnedJobId(null);
    setDeployments(null);
    setDeploymentsError(null);
    setIsLoadingDeployments(false);
    setConfirmingDeploy(false);
    setConfirmingRollbackTargetId(null);
    setMembers(null);
    setMembersError(null);
    setMembersForbidden(false);
    setMemberDrafts({});
    setBusyMemberId(null);
    // Everything still in flight belongs to the previous project: claiming a
    // fresh token per loader makes each pending response stale before it lands.
    instancesGuardRef.current.next();
    readmeGuardRef.current.next();
    guardFileRef.current.next();
    deployGuardRef.current.next();
    recentJobsGuardRef.current.next();
    deploymentsGuardRef.current.next();
    membersGuardRef.current.next();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [projectId]);

  // The App re-opens the modal with an explicit target tab (e.g. project card
  // "terminal"); following the prop keeps that shortcut meaningful.
  useEffect(() => {
    setActiveTab(defaultTab);
  }, [defaultTab]);

  // Server truth (poll refresh or a save response) meets the tags editor:
  // a clean editor adopts the server value; a dirty draft is kept, and when the
  // server value moved underneath it the conflict is surfaced instead of
  // silently replacing either side. A project switch is owned by the reset
  // effect above (its state updates are not visible yet here).
  useEffect(() => {
    if (tagsProjectIdRef.current !== projectId) {
      tagsProjectIdRef.current = projectId;
      return;
    }
    const sync = reconcileDraft({
      draft: tagsInput,
      server: tagsJoined,
      previousServer: tagsServerJoinedRef.current,
      dirty: isEditingTags,
      same: (a, b) => a === b,
    });
    tagsServerJoinedRef.current = tagsJoined;
    if (sync.value !== tagsInput) {
      setTagsInput(sync.value);
    }
    setTagsNotice(
      sync.conflict
        ? '服务端标签已被其他会话修改（当前值已刷新为最新）。你的草稿仍然保留：可点「采用服务端最新值」放弃草稿，或继续保存以覆盖。'
        : null,
    );
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [tagsJoined, isEditingTags, projectId]);

  useEffect(() => {
    if (activeTab === 'overview' || activeTab === 'logs') {
      loadInstances();
    }
    if (activeTab === 'logs') {
      loadRecentJobs();
    }
    if (activeTab === 'overview') {
      fetchReadme();
    }
    if (activeTab === 'env') {
      if (selectedFile === DEFAULT_CONFIG_PATH) {
        // `.env` is never served by the files API (403 SECRET_PATH_FORBIDDEN
        // by design); the structured editor below loads its own data. Bumping
        // the file guard drops any ordinary-file read still in flight.
        guardFileRef.current.next();
        setFile(null);
        setDraftContent('');
        setFileError(null);
        setFileMessage(null);
      } else {
        fetchConfigFile(selectedFile);
      }
    }
    if (activeTab === 'deploy') {
      loadDeployData();
      loadDeployments();
    }
    if (activeTab === 'members') {
      loadMembers();
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeTab, projectId, configPath, selectedFile]);

  // Pick a sensible instance once the list arrives (prefer RUNNING).
  useEffect(() => {
    if (!instances || instances.length === 0) return;
    if (selectedInstanceId && instances.some(i => i.instanceId === selectedInstanceId)) return;
    const preferred = instances.find(i => i.status === 'RUNNING') ?? instances[0];
    setSelectedInstanceId(preferred.instanceId);
  }, [instances, selectedInstanceId]);

  const selectedInstance = (instances ?? []).find(i => i.instanceId === selectedInstanceId) ?? null;
  // A pinned job (chosen from the recent-jobs list) wins over the instance's
  // job; clearing the pin falls back to the selected instance.
  const selectedJobId = pinnedJobId ?? selectedInstance?.jobId ?? null;

  // Cursor-based log reading: pull one chunk, continue while not EOF.
  useEffect(() => {
    if (activeTab !== 'logs' || !selectedJobId) return;
    let cancelled = false;
    let timer: number | undefined;
    cursorRef.current = null;
    setLogText('');
    setLogError(null);
    setLogState('loading');
    const tick = async () => {
      try {
        const chunk = await api.jobs.logs(selectedJobId, cursorRef.current);
        if (cancelled) return;
        cursorRef.current = chunk.nextCursor;
        setLogText(prev => prev + chunk.text);
        setLogState(chunk.eof ? 'done' : 'streaming');
        if (!chunk.eof) {
          timer = window.setTimeout(tick, 2000);
        }
      } catch (error) {
        if (!cancelled) {
          setLogError(describeError(error));
          setLogState('error');
        }
      }
    };
    tick();
    return () => {
      cancelled = true;
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [activeTab, selectedJobId, logRefreshKey]);

  useEffect(() => {
    if (logEndRef.current) {
      logEndRef.current.scrollIntoView({ behavior: 'smooth' });
    }
  }, [logText]);

  if (!project) return null;

  const isRunning = project.process.status === 'running';

  const handleSaveTagsSubmit = async () => {
    const newTags = tagsInput
      .split(',')
      .map(t => t.trim())
      .filter(Boolean);
    setIsSavingTags(true);
    setTagsError(null);
    const failure = await onSaveTags(project, newTags);
    setIsSavingTags(false);
    if (failure) {
      // Refused (validation, 409/412, network): the draft stays open and the
      // baseline is not advanced - only a real acceptance closes the editor.
      setTagsError(failure);
      return;
    }
    setTagsNotice(null);
    setIsEditingTags(false);
  };

  // Explicit conflict resolution: drop the draft and continue from server truth.
  const adoptServerTags = () => {
    setTagsInput(tagsJoined);
    setIsEditingTags(false);
    setTagsError(null);
    setTagsNotice(null);
  };

  const saveConfigFile = async () => {
    if (!projectId || !file) return;
    setIsSavingFile(true);
    setFileMessage(null);
    setFileError(null);
    try {
      const updated = await api.files.write(projectId, selectedFile, draftContent, file.etag);
      setFile(updated);
      setDraftContent(updated.content);
      setFileMessage('文件已保存；服务端返回了新的 ETag，后续保存以它为准。');
    } catch (error) {
      if (isApiError(error) && error.status === 412) {
        setFileError('文件已被其他会话修改（If-Match 不符，412）。请重新加载该文件后再提交保存。');
      } else {
        setFileError(describeError(error));
      }
    } finally {
      setIsSavingFile(false);
    }
  };

  // Sensitive submissions are two-step: the first click only validates the
  // draft and opens an inline confirmation of the exact payload; nothing is
  // sent until the operator confirms that payload a second time.
  const requestDeployConfirmation = () => {
    const target = (targets ?? []).find(t => t.id === deployTargetId) ?? null;
    if (!target) {
      setTargetsError('请先选择一个部署目标（target）。');
      return;
    }
    const version = deployVersion.trim();
    if (!VERSION_LABEL_PATTERN.test(version)) {
      setTargetsError('版本标签必须匹配 [A-Za-z0-9][A-Za-z0-9._-]{0,127}（与服务端规则一致）。');
      return;
    }
    if (!deployConfigId) {
      setTargetsError('发布必须固定一个配置版本（configVersionId），当前项目没有可选的配置版本。');
      return;
    }
    setTargetsError(null);
    setDeployActionError(null);
    setConfirmingDeploy(true);
  };

  const performDeploy = async () => {
    const target = (targets ?? []).find(t => t.id === deployTargetId) ?? null;
    const version = deployVersion.trim();
    if (!target || !VERSION_LABEL_PATTERN.test(version) || !deployConfigId) {
      setConfirmingDeploy(false);
      return;
    }
    setIsSubmittingDeploy(true);
    setTargetsError(null);
    setDeployActionError(null);
    try {
      const failure = await onSubmitDeploy(
        project,
        { targetId: target.id, version, configVersionId: deployConfigId },
        target.etag,
      );
      if (failure) {
        // Refused: the version draft is kept, and reloading refreshes the
        // target ETag so a retry after 412 carries the current baseline.
        setDeployActionError(failure);
      } else {
        setDeployVersion('');
      }
      setConfirmingDeploy(false);
      await loadDeployData();
      await loadDeployments();
    } finally {
      setIsSubmittingDeploy(false);
    }
  };

  const runHealthCheck = async (targetId: string) => {
    setBusyTargetId(targetId);
    try {
      await onHealthCheck(targetId);
      await loadDeployData();
      await loadDeployments();
    } finally {
      setBusyTargetId(null);
    }
  };

  const requestRollbackConfirmation = (target: TargetView) => {
    const releaseId = (rollbackInputs[target.id] ?? '').trim();
    if (!RELEASE_ID_PATTERN.test(releaseId)) {
      setTargetsError('releaseId 必须是十进制正整数（与服务端标识规则一致）。');
      return;
    }
    setTargetsError(null);
    setDeployActionError(null);
    setConfirmingRollbackTargetId(target.id);
  };

  const performRollback = async (target: TargetView) => {
    const releaseId = (rollbackInputs[target.id] ?? '').trim();
    if (!RELEASE_ID_PATTERN.test(releaseId)) {
      setConfirmingRollbackTargetId(null);
      return;
    }
    setBusyTargetId(target.id);
    setTargetsError(null);
    setDeployActionError(null);
    try {
      const failure = await onRollback(target.id, releaseId, target.etag);
      if (failure) {
        // Refused: keep the releaseId draft and refresh the target so the next
        // attempt uses the current ETag instead of looping on 412.
        setDeployActionError(`目标 #${target.id} 回滚被拒绝：${failure}`);
      } else {
        setRollbackInputs(prev => ({ ...prev, [target.id]: '' }));
      }
      setConfirmingRollbackTargetId(null);
      await loadDeployData();
      await loadDeployments();
    } finally {
      setBusyTargetId(null);
    }
  };

  // A history row's release can be named as the rollback target; the flow then
  // continues through the same two-step confirmation as a typed id.
  const rollbackFromHistory = (deployment: DeploymentView) => {
    if (!deployment.releaseId) return;
    const target = (targets ?? []).find(t => t.id === deployment.targetId);
    if (!target) {
      setDeploymentsError(
        `目标 #${deployment.targetId} 当前不在目标列表中（未加载或未注册），无法从此条目发起回滚。`,
      );
      return;
    }
    setDeploymentsError(null);
    setDeployActionError(null);
    setRollbackInputs(prev => ({ ...prev, [target.id]: deployment.releaseId as string }));
    setConfirmingRollbackTargetId(target.id);
  };

  // The cross-panel link: a deployment's job opens in the log tab, where its
  // traceId connects to the audit record.
  const openJobLogs = (jobId: string) => {
    setPinnedJobId(jobId);
    setActiveTab('logs');
  };

  const changeMemberRole = (memberId: string, role: ProjectRole) => {
    setMemberDrafts(prev => {
      const draft = prev[memberId];
      if (!draft) return prev;
      // Prune capabilities the target role cannot hold (server policy mirrored
      // locally); the server still rejects an incompatible combination with 409.
      const allowed = CAPABILITIES_BY_ROLE[role];
      return {
        ...prev,
        [memberId]: { projectRole: role, capabilities: draft.capabilities.filter(c => allowed.includes(c)) },
      };
    });
  };

  const toggleMemberCapability = (memberId: string, capability: Capability) => {
    setMemberDrafts(prev => {
      const draft = prev[memberId];
      if (!draft) return prev;
      const has = draft.capabilities.includes(capability);
      return {
        ...prev,
        [memberId]: {
          ...draft,
          capabilities: has
            ? draft.capabilities.filter(c => c !== capability)
            : [...draft.capabilities, capability],
        },
      };
    });
  };

  const isMemberDirty = (member: MemberView) => {
    const draft = memberDrafts[member.id];
    if (!draft) return false;
    const granted = [...member.capabilities].sort().join(',');
    const next = [...draft.capabilities].sort().join(',');
    return draft.projectRole !== member.projectRole || granted !== next;
  };

  const saveMember = async (member: MemberView) => {
    if (!projectId || !members) return;
    const draft = memberDrafts[member.id];
    if (!draft) return;
    setBusyMemberId(member.id);
    setMembersError(null);
    try {
      await api.projects.setMember(
        projectId,
        { userId: member.userId, projectRole: draft.projectRole, capabilities: draft.capabilities },
        members.ifMatch,
      );
      // The PUT response ETag is the member row's version, not the project
      // registry version, so reload to get the bumped If-Match for the next save.
      await loadMembers();
    } catch (error) {
      if (isApiError(error) && error.status === 412) {
        await loadMembers();
        setMembersError('成员名册已被其他会话修改（If-Match 不符，412）；已重新拉取最新名册，请确认后再次提交。');
      } else if (isApiError(error) && error.status === 403) {
        setMembersError('服务端拒绝了成员写入（403）：成员管理仅限 ADMIN 全局权限。');
      } else {
        setMembersError(describeError(error));
      }
    } finally {
      setBusyMemberId(null);
    }
  };

  const canEditContent = Boolean(file?.editable);
  const isDirty = Boolean(file) && draftContent !== file?.content;

  const logStateBadge: Record<typeof logState, { text: string; className: string }> = {
    idle: { text: '未开始', className: 'text-slate-400 bg-slate-900 border-slate-700' },
    loading: { text: '加载中', className: 'text-indigo-300 bg-indigo-950/70 border-indigo-600/40' },
    streaming: { text: '流式读取中', className: 'text-emerald-300 bg-emerald-950/70 border-emerald-600/40' },
    done: { text: '已结束（EOF）', className: 'text-slate-300 bg-slate-900 border-slate-700' },
    error: { text: '读取失败', className: 'text-rose-300 bg-rose-950/70 border-rose-600/40' },
  };

  return (
    <div className="fixed inset-0 z-50 bg-slate-950/80 backdrop-blur-sm flex items-center justify-center p-3 md:p-6 overflow-hidden">
      <div className="bg-slate-900 border border-slate-800 rounded-2xl w-full max-w-5xl h-[90vh] flex flex-col shadow-2xl overflow-hidden animate-in fade-in zoom-in-95 duration-200">

        {/* Header */}
        <div className="px-6 py-4 border-b border-slate-800 flex items-center justify-between bg-slate-950/50">
          <div className="flex items-center gap-3">
            <div className="p-2 bg-indigo-500/10 rounded-xl text-indigo-400">
              <Folder className="w-5 h-5" />
            </div>
            <div>
              <div className="flex items-center gap-2">
                <h2 className="text-lg font-bold text-white">{project.name}</h2>
                <span className="px-2 py-0.5 rounded text-xs font-mono bg-slate-800 text-indigo-300 border border-slate-700">
                  {project.ecosystem}
                </span>
                {isRunning && (
                  <span className="inline-flex items-center gap-1 px-2.5 py-0.5 rounded-full text-xs font-mono bg-emerald-950 text-emerald-400 border border-emerald-500/40">
                    <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse"></span>
                    运行中 {project.port ? `:${project.port}` : ''}
                  </span>
                )}
              </div>
              <p className="text-xs font-mono text-slate-400 truncate max-w-lg">{project.path}</p>
            </div>
          </div>

          <div className="flex items-center gap-2">
            {onCleanCache && (
              <button
                onClick={() => onCleanCache(project)}
                className="px-3 py-1.5 bg-slate-800 hover:bg-red-500/20 text-slate-300 hover:text-red-300 border border-slate-700 hover:border-red-500/30 rounded-xl text-xs font-semibold flex items-center gap-1.5 transition-colors"
                title="冻结清理计划并确认（Runner 的 CLEANUP 执行尚未实现）"
              >
                <PackageX className="w-3.5 h-3.5 text-amber-400" />
                <span className="hidden sm:inline">清理缓存/依赖</span>
              </button>
            )}

            <button
              onClick={onClose}
              className="p-2 text-slate-400 hover:text-white rounded-lg hover:bg-slate-800 transition-colors"
            >
              <X className="w-5 h-5" />
            </button>
          </div>
        </div>

        {/* Navigation Tabs */}
        <div className="px-6 border-b border-slate-800 bg-slate-950/30 flex gap-4 text-xs font-medium text-slate-400 overflow-x-auto">
          {(
            [
              { id: 'overview', label: '概览与文档', icon: <FileText className="w-4 h-4" /> },
              { id: 'scripts', label: `脚本与运行器 (${project.scripts.length})`, icon: <Play className="w-4 h-4" /> },
              { id: 'env', label: '配置文件 (.env / package.json)', icon: <Code className="w-4 h-4" /> },
              { id: 'logs', label: '任务日志', icon: <Activity className="w-4 h-4" />, pulse: isRunning },
              { id: 'terminal', label: '终端说明', icon: <Terminal className="w-4 h-4 text-amber-400" /> },
              { id: 'deploy', label: '部署与发布', icon: <Rocket className="w-4 h-4 text-indigo-400" /> },
              { id: 'members', label: '成员与权限', icon: <Users className="w-4 h-4 text-cyan-400" /> },
            ] as Array<{ id: TabKey; label: string; icon: React.ReactNode; pulse?: boolean }>
          ).map(tab => (
            <button
              key={tab.id}
              onClick={() => setActiveTab(tab.id)}
              className={`py-3 border-b-2 transition-colors flex items-center gap-1.5 whitespace-nowrap ${
                activeTab === tab.id
                  ? 'border-indigo-500 text-indigo-400 font-semibold'
                  : 'border-transparent hover:text-slate-200'
              }`}
            >
              {tab.icon}
              {tab.label}
              {tab.pulse && <span className="w-2 h-2 rounded-full bg-emerald-400 animate-pulse"></span>}
            </button>
          ))}
        </div>

        {/* Tab Content Body */}
        <div className="flex-1 overflow-y-auto p-6">

          {/* TAB 1: OVERVIEW & README */}
          {activeTab === 'overview' && (
            <div className="space-y-6">

              {/* Info grid */}
              <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
                <div className="bg-slate-950/60 p-4 border border-slate-800 rounded-xl space-y-1">
                  <span className="text-xs text-slate-400">框架 / 生态</span>
                  <p className="text-sm font-bold text-white">{project.framework || project.ecosystem}</p>
                </div>
                <div className="bg-slate-950/60 p-4 border border-slate-800 rounded-xl space-y-1">
                  <span className="text-xs text-slate-400">Git 分支</span>
                  <p className="text-sm font-mono text-indigo-300 flex items-center gap-1">
                    <GitBranch className="w-3.5 h-3.5 text-indigo-400" />
                    {project.gitBranch || '未检测到 Git 分支'}
                  </p>
                </div>
                <div className="bg-slate-950/60 p-4 border border-slate-800 rounded-xl space-y-1">
                  <span className="text-xs text-slate-400">门户入口</span>
                  {project.portalConfig ? (
                    <p className="text-sm text-white truncate">
                      {project.portalConfig.portalTitle || project.name}
                      <span className="ml-2 text-[11px] font-mono text-slate-400">
                        {project.portalConfig.isPublished ? '已发布' : '未发布'}
                      </span>
                    </p>
                  ) : (
                    <p className="text-sm text-slate-400">未配置门户入口</p>
                  )}
                  {onConfigurePortal && (
                    <button
                      onClick={() => onConfigurePortal(project)}
                      className="text-[11px] text-indigo-400 hover:underline"
                    >
                      配置门户
                    </button>
                  )}
                </div>
              </div>

              {/* Tags Editor */}
              <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-4 space-y-3">
                <div className="flex items-center justify-between gap-4">
                  <div className="flex items-center gap-2 min-w-0">
                    <Tag className="w-4 h-4 text-indigo-400 shrink-0" />
                    <span className="text-xs font-semibold text-slate-300 shrink-0">项目标签:</span>
                    {isEditingTags ? (
                      <input
                        type="text"
                        value={tagsInput}
                        onChange={(e) => setTagsInput(e.target.value)}
                        placeholder="前端, 后端, ai"
                        className="px-3 py-1 bg-slate-900 border border-indigo-500 rounded text-xs text-white font-mono focus:outline-none"
                      />
                    ) : (
                      <div className="flex flex-wrap gap-1">
                        {project.tags.length === 0 && <span className="text-xs text-slate-500">无标签</span>}
                        {project.tags.map((t, i) => (
                          <span key={i} className="px-2 py-0.5 rounded text-[11px] bg-slate-800 text-slate-300 border border-slate-700">
                            #{t}
                          </span>
                        ))}
                      </div>
                    )}
                  </div>
                  {isEditingTags ? (
                    <button
                      onClick={handleSaveTagsSubmit}
                      disabled={isSavingTags}
                      className="px-3 py-1 bg-indigo-600 hover:bg-indigo-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded text-xs font-medium shrink-0"
                    >
                      {isSavingTags ? '保存中...' : '保存标签'}
                    </button>
                  ) : (
                    <button
                      onClick={() => {
                        setTagsInput(project.tags.join(', '));
                        setIsEditingTags(true);
                      }}
                      className="text-xs text-indigo-400 hover:underline shrink-0"
                    >
                      编辑标签
                    </button>
                  )}
                </div>
                {tagsError && (
                  <div className="text-[11px] font-mono text-rose-300 bg-rose-950/50 border border-rose-800/60 rounded-lg p-2.5">
                    {tagsError}
                  </div>
                )}
                {tagsNotice && (
                  <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2 text-[11px] font-mono text-amber-300 bg-amber-950/40 border border-amber-800/60 rounded-lg p-2.5">
                    <span>{tagsNotice}</span>
                    <button
                      onClick={adoptServerTags}
                      className="shrink-0 px-2.5 py-1 bg-amber-600/20 hover:bg-amber-600/40 border border-amber-600/50 rounded-lg text-amber-200 transition-colors"
                    >
                      采用服务端最新值
                    </button>
                  </div>
                )}
              </div>

              {/* Cache & Dependency Maintenance Card */}
              <div className="bg-slate-950 border border-slate-800 rounded-xl p-4 flex flex-col sm:flex-row sm:items-center justify-between gap-3 shadow-sm">
                <div className="flex items-start sm:items-center gap-3">
                  <div className="p-2.5 rounded-xl bg-amber-500/10 border border-amber-500/20 text-amber-400 shrink-0 mt-0.5 sm:mt-0">
                    <PackageX className="w-5 h-5" />
                  </div>
                  <div>
                    <div className="flex items-center gap-2">
                      <h4 className="text-xs font-bold text-white">缓存与冗余依赖包维护</h4>
                      <span className="px-1.5 py-0.2 rounded text-[10px] font-mono bg-indigo-950 text-indigo-300 border border-indigo-800/40">
                        计划冻结 + 单次确认
                      </span>
                    </div>
                    <p className="text-[11px] text-slate-400 mt-0.5 leading-relaxed">
                      对白名单目录（node_modules、dist、.next 等）冻结一份清理计划并确认。本阶段 Runner
                      尚未实现 CLEANUP 执行，确认后的任务会被冻结为 UNKNOWN，不会删除任何文件。
                    </p>
                  </div>
                </div>

                {onCleanCache && (
                  <button
                    onClick={() => onCleanCache(project)}
                    className="px-3.5 py-2 bg-slate-900 hover:bg-red-500/20 text-slate-200 hover:text-red-300 border border-slate-700 hover:border-red-500/30 rounded-xl text-xs font-semibold flex items-center justify-center gap-2 transition-all shrink-0 hover:scale-[1.01]"
                  >
                    <PackageX className="w-3.5 h-3.5 text-amber-400" />
                    <span>清理缓存 / node_modules</span>
                  </button>
                )}
              </div>

              {/* Observed Instances */}
              <div className="bg-slate-950 border border-slate-800 rounded-xl p-5 space-y-4">
                <div className="flex items-center justify-between pb-3 border-b border-slate-800">
                  <div className="flex items-center gap-2">
                    <Server className="w-4 h-4 text-emerald-400" />
                    <h3 className="text-xs font-mono font-semibold uppercase text-slate-300 tracking-wider">
                      观测到的运行实例
                    </h3>
                  </div>
                  <button
                    onClick={loadInstances}
                    className="text-xs text-slate-400 hover:text-white flex items-center gap-1.5 transition-colors"
                  >
                    <RefreshCw className={`w-3.5 h-3.5 ${instances === null && !instancesError ? 'animate-spin text-emerald-400' : ''}`} />
                    <span>刷新实例</span>
                  </button>
                </div>

                {instancesError ? (
                  <div className="text-xs font-mono text-rose-300 bg-rose-950/50 border border-rose-800/60 rounded-lg p-3">
                    {instancesError}
                  </div>
                ) : instances === null ? (
                  <div className="py-6 text-center text-xs font-mono text-slate-500">正在读取实例...</div>
                ) : instances.length === 0 ? (
                  <div className="py-6 text-center text-xs font-mono text-slate-500 italic">
                    当前没有观测到的运行实例。实例由受控任务启动，Runner 上报后出现在这里。
                  </div>
                ) : (
                  <div className="space-y-2">
                    {instances.map(instance => (
                      <div
                        key={instance.instanceId}
                        className="bg-slate-900/60 border border-slate-800 rounded-xl p-3 flex flex-col sm:flex-row sm:items-center justify-between gap-3 text-xs"
                      >
                        <div className="space-y-1 min-w-0">
                          <div className="flex items-center gap-2 flex-wrap">
                            <span className={`px-2 py-0.5 rounded-full font-mono border ${instanceTone(instance.status)}`}>
                              {instance.status}
                            </span>
                            <span className="font-mono text-slate-300">实例 #{instance.instanceId}</span>
                            <span className="font-mono text-slate-500">目标 #{instance.targetId}</span>
                            <span className="font-mono text-slate-500">任务 #{instance.jobId}</span>
                          </div>
                          <div className="flex items-center gap-3 font-mono text-[11px] text-slate-400 flex-wrap">
                            <span>启动人: {instance.startedBy}</span>
                            <span>启动于: {instance.startedAt}</span>
                            <span>端口: {instance.port != null ? `:${instance.port}` : '未分配'}</span>
                            <span>期望状态: {instance.desiredState}</span>
                          </div>
                        </div>
                        <div className="shrink-0 flex items-center gap-2">
                          <HeartPulse className="w-3.5 h-3.5 text-slate-500" />
                          <span className={`px-2 py-0.5 rounded font-mono border ${healthTone(instance.health.status, instance.health.checkedAt)}`}>
                            {healthText(instance.health)}
                          </span>
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>

              {/* README Render Box */}
              <div className="bg-slate-950 border border-slate-800 rounded-xl p-5">
                <div className="flex items-center justify-between pb-3 border-b border-slate-800 mb-4">
                  <h3 className="text-xs font-mono font-semibold uppercase text-slate-400 tracking-wider flex items-center gap-2">
                    <FileText className="w-4 h-4 text-indigo-400" /> README.md 说明文档
                  </h3>
                  <button
                    onClick={fetchReadme}
                    className="text-xs text-slate-400 hover:text-white flex items-center gap-1"
                  >
                    <RefreshCw className="w-3.5 h-3.5" /> 刷新文档
                  </button>
                </div>

                {readmeState === 'loading' ? (
                  <div className="text-xs text-slate-400 font-mono py-8 text-center">正在加载 README...</div>
                ) : readmeState === 'missing' ? (
                  <div className="text-xs text-slate-500 font-mono py-8 text-center italic">
                    当前项目目录下未找到 README.md 文件。
                  </div>
                ) : readmeState === 'error' ? (
                  <div className="text-xs font-mono text-rose-300 bg-rose-950/50 border border-rose-800/60 rounded-lg p-3">
                    {readme}
                  </div>
                ) : (
                  <pre className="text-xs text-slate-300 font-mono whitespace-pre-wrap leading-relaxed max-h-[350px] overflow-y-auto">
                    {readme}
                  </pre>
                )}
              </div>

            </div>
          )}

          {/* TAB 2: SCRIPTS & RUNNER */}
          {activeTab === 'scripts' && (
            <div className="space-y-6">

              <div className="bg-indigo-950/40 border border-indigo-800/50 rounded-xl p-3.5 flex items-start gap-2.5">
                <ShieldCheck className="w-4 h-4 text-indigo-400 shrink-0 mt-0.5" />
                <p className="text-[11px] text-slate-300 leading-relaxed">
                  脚本以已注册版本提交：界面只做路由，服务端会重新校验类型（COMMAND / SERVICE）、启用状态与敏感类别；
                  自由命令或自定义端口不会随请求发送（契约不接受）。
                </p>
              </div>

              <div className="space-y-3">
                <h3 className="text-xs font-mono font-semibold uppercase text-slate-400 tracking-wider">
                  已注册的项目脚本
                </h3>
                {project.scripts.length === 0 ? (
                  <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-8 text-center text-slate-500 text-xs">
                    该项目没有已注册的脚本。
                  </div>
                ) : (
                  <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                    {project.scripts.map((script) => (
                      <div
                        key={script.id}
                        className="bg-slate-950/80 border border-slate-800 rounded-xl p-4 flex items-center justify-between gap-3 hover:border-slate-700 transition-all"
                      >
                        <div className="space-y-1 truncate">
                          <div className="flex items-center gap-2">
                            <span className="font-bold text-sm text-white">{script.name}</span>
                            {script.enabled === false ? (
                              <span className="px-1.5 py-0.2 rounded text-[10px] font-mono bg-rose-950/70 text-rose-300 border border-rose-700/50">
                                已禁用/已归档
                              </span>
                            ) : (
                              <span className="px-1.5 py-0.2 rounded text-[10px] font-mono bg-emerald-950/70 text-emerald-300 border border-emerald-700/50">
                                可提交
                              </span>
                            )}
                          </div>
                          <div className="text-xs font-mono text-slate-400 truncate">
                            {script.command}
                          </div>
                        </div>

                        <button
                          onClick={() => onRunScript(project, script.id)}
                          disabled={script.enabled === false}
                          className="px-3 py-1.5 bg-emerald-600 hover:bg-emerald-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-medium flex items-center gap-1.5 shrink-0"
                        >
                          <Play className="w-3.5 h-3.5 fill-current" />
                          <span>运行</span>
                        </button>
                      </div>
                    ))}
                  </div>
                )}
              </div>

            </div>
          )}

          {/* TAB 3: CONFIGURATION (.env structured editor / ordinary file viewer) */}
          {activeTab === 'env' && (
            <div className="space-y-4">

              <div className="flex flex-col sm:flex-row items-center justify-between gap-3 bg-slate-950/60 p-3 border border-slate-800 rounded-xl">

                <div className="flex items-center gap-2 overflow-x-auto w-full sm:w-auto">
                  {CONFIG_FILES.map((filename) => (
                    <button
                      key={filename}
                      onClick={() => setSelectedFile(filename)}
                      className={`px-3 py-1.5 rounded-lg text-xs font-mono transition-colors whitespace-nowrap ${
                        selectedFile === filename
                          ? 'bg-indigo-600 text-white font-bold'
                          : 'bg-slate-800/80 text-slate-400 hover:bg-slate-700'
                      }`}
                    >
                      {filename}
                    </button>
                  ))}
                </div>

                {selectedFile !== DEFAULT_CONFIG_PATH && (
                  <div className="flex items-center gap-2 w-full sm:w-auto justify-end">
                    <button
                      onClick={() => {
                        if (isDirty && !window.confirm('当前有未保存的修改，重新加载会丢弃它们。确定继续？')) return;
                        fetchConfigFile(selectedFile);
                      }}
                      disabled={isLoadingFile}
                      className="px-3 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 rounded-lg text-xs flex items-center gap-1.5"
                      title="重新读取服务端当前版本（If-Match 基线随之刷新）"
                    >
                      <RefreshCw className={`w-3.5 h-3.5 ${isLoadingFile ? 'animate-spin' : ''}`} />
                      <span>重新加载</span>
                    </button>
                    <button
                      onClick={saveConfigFile}
                      disabled={isSavingFile || !canEditContent || !isDirty}
                      className="px-4 py-1.5 bg-emerald-600 hover:bg-emerald-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-semibold flex items-center gap-1.5"
                      title={!canEditContent ? '该文件不可编辑（服务端 editable=false）' : undefined}
                    >
                      <Save className="w-3.5 h-3.5" />
                      <span>{isSavingFile ? '保存中...' : '保存（If-Match）'}</span>
                    </button>
                  </div>
                )}

              </div>

              {selectedFile === DEFAULT_CONFIG_PATH ? (
                projectId ? (
                  <ConfigVersionEditor projectId={projectId} relativePath={DEFAULT_CONFIG_PATH} />
                ) : null
              ) : (
                <>
                  {fileError && (
                    <div className="p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
                      {fileError}
                    </div>
                  )}
                  {fileMessage && (
                    <div className="p-2.5 rounded-lg text-xs font-mono bg-emerald-950/80 text-emerald-300 border border-emerald-800">
                      {fileMessage}
                    </div>
                  )}
                  {file && !file.editable && (
                    <div className="p-2.5 rounded-lg text-xs font-mono bg-slate-950 text-slate-300 border border-slate-800">
                      该文件在服务端登记为只读（editable=false），保存会被拒绝。
                    </div>
                  )}
                  {file && (
                    <div className="text-[11px] font-mono text-slate-500">
                      {file.relativePath} · ETag {file.etag} {isDirty ? '· 有未保存修改' : ''}
                    </div>
                  )}

                  <div className="bg-slate-950 border border-slate-800 rounded-xl p-3">
                    {isLoadingFile ? (
                      <div className="py-12 text-center text-xs font-mono text-slate-400">正在读取配置文件...</div>
                    ) : file ? (
                      <textarea
                        value={draftContent}
                        onChange={(e) => setDraftContent(e.target.value)}
                        readOnly={!canEditContent}
                        rows={18}
                        className={`w-full bg-slate-950 text-slate-200 font-mono text-xs p-3 focus:outline-none focus:ring-1 focus:ring-indigo-500 rounded-lg resize-none leading-relaxed ${
                          canEditContent ? '' : 'opacity-70 cursor-not-allowed'
                        }`}
                      />
                    ) : (
                      <div className="py-12 text-center text-xs font-mono text-slate-500 italic">
                        选择上方文件名以读取内容（读取失败时错误会显示在这里）。
                      </div>
                    )}
                  </div>
                </>
              )}

            </div>
          )}

          {/* TAB 4: TASK LOGS (chunked job reads; source = pinned job or instance job) */}
          {activeTab === 'logs' && (
            <div className="space-y-3">

              {/* Recent jobs: the log source list (server order, newest first) */}
              <div className="bg-slate-950/80 p-3 border border-slate-800 rounded-xl space-y-2">
                <div className="flex items-center justify-between gap-2">
                  <div className="flex items-center gap-2">
                    <Activity className="w-3.5 h-3.5 text-indigo-400" />
                    <span className="text-xs text-slate-300 font-semibold">最近任务（点击选择日志来源）</span>
                  </div>
                  <button
                    onClick={loadRecentJobs}
                    disabled={isLoadingJobs}
                    className="flex items-center gap-1 text-[11px] font-mono text-slate-400 hover:text-white transition-colors disabled:opacity-50"
                    title="重新读取最近任务"
                  >
                    <RefreshCw className={`w-3 h-3 ${isLoadingJobs ? 'animate-spin' : ''}`} />
                    刷新
                  </button>
                </div>

                {recentJobsError && (
                  <div className="p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
                    最近任务读取失败：{recentJobsError}
                  </div>
                )}

                {recentJobs === null && !recentJobsError ? (
                  <div className="py-3 text-center text-[11px] font-mono text-slate-500">正在读取最近任务...</div>
                ) : recentJobs && recentJobs.length === 0 ? (
                  <div className="py-3 text-center text-[11px] font-mono text-slate-500 italic">
                    该项目还没有任务记录。提交一次受控任务（脚本运行/发布/健康检查/清理）后会出现在这里。
                  </div>
                ) : (
                  <div className="max-h-44 overflow-y-auto divide-y divide-slate-800/70 border border-slate-800/70 rounded-lg">
                    {(recentJobs ?? []).map(job => {
                      const isPinnedSource = pinnedJobId === job.id;
                      const isSource = job.id === selectedJobId;
                      const isInstanceJob = job.id === selectedInstance?.jobId;
                      return (
                        <button
                          key={job.id}
                          onClick={() => setPinnedJobId(isPinnedSource ? null : job.id)}
                          className={`w-full flex items-center gap-2 px-2.5 py-2 text-left text-[11px] font-mono transition-colors ${
                            isSource ? 'bg-indigo-500/10' : 'hover:bg-slate-900/70'
                          }`}
                          title={isPinnedSource ? '点击取消固定（回到实例关联任务）' : '设为此面板的日志来源'}
                        >
                          <span className={`w-1.5 h-1.5 rounded-full shrink-0 ${isSource ? 'bg-indigo-400' : 'bg-slate-700'}`}></span>
                          <span className="text-white font-bold shrink-0">#{job.id}</span>
                          <span className="text-slate-400 shrink-0">{jobTypeText(job.type)}</span>
                          <JobStatusBadge status={job.status} />
                          {job.errorCode && <span className="text-rose-300 truncate">{job.errorCode}</span>}
                          {isInstanceJob && (
                            <span className="px-1.5 py-0.2 text-[10px] rounded bg-emerald-500/10 text-emerald-300 border border-emerald-500/20 shrink-0">
                              实例任务
                            </span>
                          )}
                          <span className="ml-auto text-slate-500 shrink-0">{formatUtc(job.requestedAt)}</span>
                        </button>
                      );
                    })}
                  </div>
                )}

                <p className="text-[10px] font-mono text-slate-500 leading-relaxed">
                  列表来自 GET /jobs?projectId=…（成员范围由服务端过滤）；点击任务将其固定为日志来源，再点一次取消固定并回到实例关联任务。
                </p>
              </div>

              <div className="flex flex-col sm:flex-row items-center justify-between gap-3 bg-slate-950/80 p-3 border border-slate-800 rounded-xl">
                <div className="flex items-center gap-2 w-full sm:w-auto">
                  <span className="text-xs text-slate-400 font-mono shrink-0">任务实例:</span>
                  <select
                    value={selectedInstanceId ?? ''}
                    onChange={(e) => setSelectedInstanceId(e.target.value || null)}
                    disabled={!instances || instances.length === 0}
                    className="bg-slate-900 text-slate-300 text-xs border border-slate-700 rounded-lg px-2.5 py-1.5 focus:outline-none font-mono max-w-full"
                  >
                    {(!instances || instances.length === 0) && <option value="">无可用实例</option>}
                    {(instances ?? []).map(i => (
                      <option key={i.instanceId} value={i.instanceId}>
                        #{i.instanceId} · 目标 {i.targetId} · {i.status}{i.port != null ? ` :${i.port}` : ''}
                      </option>
                    ))}
                  </select>
                  <span className={`px-2 py-0.5 rounded font-mono text-[10px] border ${logStateBadge[logState].className}`}>
                    {logStateBadge[logState].text}
                  </span>
                </div>

                <div className="flex items-center gap-2">
                  <button
                    onClick={() => onAskAi(selectedJobId)}
                    className="px-3 py-1.5 bg-purple-600 hover:bg-purple-500 text-white rounded-lg text-xs font-medium flex items-center gap-1.5"
                    title="打开 AI 助手（附带当前选中任务的脱敏日志尾部与存储态作为上下文）"
                  >
                    <Sparkles className="w-3 h-3 text-purple-200" />
                    <span>AI 诊断</span>
                  </button>

                  <button
                    onClick={() => setLogRefreshKey(k => k + 1)}
                    disabled={!selectedJobId}
                    className="px-3 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 rounded-lg text-xs flex items-center gap-1"
                  >
                    <RefreshCw className="w-3.5 h-3.5" /> 重新读取
                  </button>

                  {isRunning && (
                    <button
                      onClick={() => onStopProcess(project)}
                      className="px-3 py-1.5 bg-red-600 hover:bg-red-500 text-white rounded-lg text-xs font-semibold flex items-center gap-1"
                    >
                      <Square className="w-3 h-3 fill-current" /> 停止
                    </button>
                  )}
                </div>
              </div>

              {/* Selected job: stored state + the traceId/audit link (same panel the cleanup console uses) */}
              {selectedJobId && <JobStatusPanel jobId={selectedJobId} />}

              <div className="bg-slate-950 border border-slate-800 rounded-xl p-4 font-mono text-xs h-[380px] overflow-y-auto">
                {logState === 'error' && logError ? (
                  <div className="text-rose-300 bg-rose-950/50 border border-rose-800/60 rounded-lg p-3">{logError}</div>
                ) : !selectedJobId ? (
                  <div className="text-slate-500 italic py-8 text-center">
                    没有选中的任务：请在上方“最近任务”中选择一个任务，或让实例列表出现带关联任务的实例。
                  </div>
                ) : logText === '' ? (
                  <div className="text-slate-500 italic py-8 text-center">
                    {logState === 'loading' ? '正在读取日志块...' : '该任务暂未产生日志输出。'}
                  </div>
                ) : (
                  <pre className="text-slate-200 whitespace-pre-wrap break-all leading-relaxed">{logText}</pre>
                )}
                <div ref={logEndRef} />
              </div>

              <p className="text-[11px] font-mono text-slate-500">
                日志按任务以游标分块读取（/jobs/&#123;jobId&#125;/logs）；EOF 后停止轮询，可用“重新读取”从头拉取。
                当前来源：{pinnedJobId ? `已固定任务 #${pinnedJobId}` : selectedInstance ? `实例 #${selectedInstance.instanceId} 关联的任务 #${selectedInstance.jobId ?? '—'}` : '无'}。
              </p>

            </div>
          )}

          {/* TAB 5: TERMINAL (honest unavailability) */}
          {activeTab === 'terminal' && (
            <div className="space-y-4">
              <div className="bg-slate-950 border border-slate-800 rounded-xl p-6 text-center space-y-3">
                <div className="w-12 h-12 rounded-2xl bg-amber-500/10 border border-amber-500/20 text-amber-400 flex items-center justify-center mx-auto">
                  <Terminal className="w-6 h-6" />
                </div>
                <h3 className="text-sm font-bold text-white">交互式终端在本阶段不可用</h3>
                <p className="text-xs text-slate-400 max-w-lg mx-auto leading-relaxed">
                  后端契约没有交互式终端端点（无 PTY 通道、无自由 shell 执行），因此本面板不会执行任何命令。
                  受控执行请通过「脚本与运行器」提交已注册脚本，标准输出与错误可通过「任务日志」按任务读取。
                </p>
                <button
                  onClick={() => setActiveTab('scripts')}
                  className="inline-flex items-center gap-2 px-4 py-2 bg-indigo-600 hover:bg-indigo-500 text-white rounded-xl text-xs font-semibold"
                >
                  <Play className="w-3.5 h-3.5 fill-current" />
                  <span>转到脚本与运行器</span>
                </button>
              </div>
            </div>
          )}

          {/* TAB 6: DEPLOYMENT & RELEASES */}
          {activeTab === 'deploy' && (
            <div className="space-y-6">

              <div className="bg-indigo-950/40 border border-indigo-800/50 rounded-xl p-3.5 flex items-start gap-2.5">
                <ShieldCheck className="w-4 h-4 text-indigo-400 shrink-0 mt-0.5" />
                <p className="text-[11px] text-slate-300 leading-relaxed">
                  发布请求只携带：目标（targetId）、版本标签（每个目标内唯一）与固定的配置版本（configVersionId）。
                  构建/启动脚本由目标注册决定，界面不能传递命令、端口或驱动；提交时附带目标当前 ETag（If-Match）与幂等键。
                </p>
              </div>

              {targetsError && (
                <div className="p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
                  {targetsError}
                </div>
              )}

              {/* Submit form */}
              <div className="bg-slate-950/80 border border-slate-800 rounded-2xl p-5 space-y-4">
                <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 pb-3 border-b border-slate-800">
                  <div className="flex items-center gap-2">
                    <Rocket className="w-4 h-4 text-indigo-400" />
                    <h3 className="text-sm font-bold text-white">提交发布任务</h3>
                  </div>
                  {project.portalConfig?.externalUrl && (
                    <button
                      onClick={() => onOpenWebPreview?.(project)}
                      className="flex items-center gap-1.5 px-3 py-1.5 bg-indigo-600/20 hover:bg-indigo-600 text-indigo-300 hover:text-white border border-indigo-500/30 rounded-lg text-xs font-medium transition-colors"
                    >
                      <Globe className="w-3.5 h-3.5" />
                      <span>打开门户访问预览</span>
                    </button>
                  )}
                </div>

                {targets === null && !targetsError ? (
                  <div className="py-6 text-center text-xs font-mono text-slate-500">正在读取部署目标...</div>
                ) : (targets ?? []).length === 0 ? (
                  <div className="py-6 text-center text-xs font-mono text-slate-500 italic">
                    该项目尚未注册部署目标（target）。目标由运维在服务端注册后才会出现在这里。
                  </div>
                ) : (
                  <>
                    <div className="grid grid-cols-1 md:grid-cols-2 gap-4 text-xs text-slate-300">
                      <div>
                        <label className="block text-slate-400 mb-1 font-medium">部署目标（target）</label>
                        <select
                          value={deployTargetId}
                          onChange={(e) => setDeployTargetId(e.target.value)}
                          className="w-full px-3 py-2 bg-slate-900 border border-slate-700 rounded-xl text-white font-mono focus:border-indigo-500 focus:outline-none"
                        >
                          {(targets ?? []).map(t => (
                            <option key={t.id} value={t.id}>
                              #{t.id} · {t.environment} · {t.driver} · :{t.port}
                            </option>
                          ))}
                        </select>
                      </div>

                      <div>
                        <label className="block text-slate-400 mb-1 font-medium">版本标签（per-target 唯一）</label>
                        <input
                          type="text"
                          value={deployVersion}
                          onChange={(e) => setDeployVersion(e.target.value)}
                          placeholder="例如 2026.09.14-1 或 v1.2.0"
                          className="w-full px-3 py-2 bg-slate-900 border border-slate-700 rounded-xl text-white font-mono placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
                        />
                      </div>

                      <div className="md:col-span-2 space-y-1.5">
                        <label className="block text-slate-400 mb-1 font-medium">
                          固定配置版本（configVersionId，必填）
                        </label>
                        <div className="flex items-center gap-2">
                          <input
                            type="text"
                            value={configPathInput}
                            onChange={(e) => setConfigPathInput(e.target.value)}
                            onKeyDown={(e) => {
                              if (e.key === 'Enter') {
                                e.preventDefault();
                                const next = configPathInput.trim();
                                if (next) setConfigPath(next);
                              }
                            }}
                            placeholder="配置相对路径，例如 .env"
                            title="配置版本按项目内相对路径维护；服务端列表要求 relativePath 查询参数"
                            className="w-56 px-3 py-2 bg-slate-900 border border-slate-700 rounded-xl text-white font-mono placeholder-slate-500 focus:border-indigo-500 focus:outline-none"
                          />
                          <button
                            onClick={() => {
                              const next = configPathInput.trim();
                              if (next) setConfigPath(next);
                            }}
                            disabled={!configPathInput.trim() || configPathInput.trim() === configPath}
                            className="flex items-center gap-1.5 px-3 py-2 bg-slate-800 hover:bg-slate-700 text-slate-200 rounded-xl text-xs font-medium transition-colors disabled:opacity-50"
                          >
                            <RefreshCw className={`w-3.5 h-3.5 ${isLoadingConfigs ? 'animate-spin' : ''}`} />
                            <span>按路径加载</span>
                          </button>
                        </div>
                        {isLoadingConfigs ? (
                          <p className="text-[11px] font-mono text-slate-500">
                            正在读取 {configPath} 的配置版本...
                          </p>
                        ) : configMissingPath ? (
                          <p className="text-[11px] font-mono text-amber-300 bg-amber-950/40 border border-amber-800/50 rounded-lg p-2.5">
                            项目在路径 {configMissingPath} 未登记配置版本（服务端 404 CONFIG_NOT_FOUND）。
                            发布必须固定一个配置版本：先经结构化配置流程为该路径创建版本，或换一个相对路径后重新加载。
                          </p>
                        ) : configVersions.length === 0 ? (
                          <p className="text-[11px] font-mono text-amber-300 bg-amber-950/40 border border-amber-800/50 rounded-lg p-2.5">
                            路径 {configPath} 下没有可选的配置版本，发布无法提交：服务端要求固定一个配置版本。
                          </p>
                        ) : (
                          <select
                            value={deployConfigId}
                            onChange={(e) => setDeployConfigId(e.target.value)}
                            className="w-full px-3 py-2 bg-slate-900 border border-slate-700 rounded-xl text-white font-mono focus:border-indigo-500 focus:outline-none"
                          >
                            {configVersions.map(c => (
                              <option key={c.id} value={c.id}>
                                #{c.id} · {c.relativePath} · v{c.versionNo}
                              </option>
                            ))}
                          </select>
                        )}
                      </div>
                    </div>

                    {confirmingDeploy ? (
                      <div className="border border-amber-600/40 bg-amber-950/30 rounded-xl p-3.5 space-y-3">
                        <div className="flex items-start gap-2.5">
                          <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
                          <div className="text-[11px] leading-relaxed text-amber-100 space-y-0.5">
                            <p className="font-semibold">确认敏感操作：提交发布任务（第二步）</p>
                            <p>
                              目标 #{deployTargetId} · 版本「{deployVersion.trim()}」· 配置版本 #{deployConfigId}。
                              Runner 将按目标注册执行构建、切换与健康校验；提交以目标当前 ETag（If-Match）为条件，
                              并携带独立幂等键。任务的真实状态请以任务记录为准。
                            </p>
                          </div>
                        </div>
                        <div className="flex justify-end gap-2">
                          <button
                            onClick={() => setConfirmingDeploy(false)}
                            disabled={isSubmittingDeploy}
                            className="px-3 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 rounded-lg text-xs"
                          >
                            取消
                          </button>
                          <button
                            onClick={performDeploy}
                            disabled={isSubmittingDeploy}
                            className="flex items-center gap-1.5 px-4 py-1.5 bg-amber-600 hover:bg-amber-500 disabled:bg-slate-800 disabled:text-slate-500 text-white font-semibold rounded-lg text-xs"
                          >
                            {isSubmittingDeploy ? (
                              <>
                                <RefreshCw className="w-3.5 h-3.5 animate-spin" />
                                <span>正在提交...</span>
                              </>
                            ) : (
                              <>
                                <Rocket className="w-3.5 h-3.5" />
                                <span>确认提交发布</span>
                              </>
                            )}
                          </button>
                        </div>
                      </div>
                    ) : (
                      <div className="flex justify-end pt-2">
                        <button
                          onClick={requestDeployConfirmation}
                          disabled={isSubmittingDeploy || configVersions.length === 0}
                          className="flex items-center gap-2 px-5 py-2.5 bg-gradient-to-r from-indigo-600 to-purple-600 hover:from-indigo-500 hover:to-purple-500 disabled:from-slate-800 disabled:to-slate-800 disabled:text-slate-500 text-white font-semibold rounded-xl transition-all shadow-lg shadow-indigo-600/20 text-xs"
                        >
                          <Rocket className="w-4 h-4" />
                          <span>提交发布任务</span>
                        </button>
                      </div>
                    )}
                  </>
                )}
              </div>

              {deployActionError && (
                <div className="p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
                  {deployActionError}
                </div>
              )}

              {/* Targets with health & rollback */}
              <div className="space-y-3">
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-2">
                    <HeartPulse className="w-4 h-4 text-emerald-400" />
                    <h4 className="text-xs font-bold text-white">目标状态与操作</h4>
                  </div>
                  <button
                    onClick={loadDeployData}
                    className="p-1 hover:bg-slate-800 text-slate-400 hover:text-white rounded transition-colors"
                  >
                    <RefreshCw className="w-3.5 h-3.5" />
                  </button>
                </div>

                {(targets ?? []).length === 0 ? (
                  <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-8 text-center text-slate-500 text-xs">
                    没有可操作的目标。
                  </div>
                ) : (
                  <div className="space-y-3">
                    {(targets ?? []).map(target => (
                      <div key={target.id} className="bg-slate-950 border border-slate-800 rounded-xl p-4 space-y-3">
                        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3 text-xs">
                          <div className="space-y-1 min-w-0">
                            <div className="flex items-center gap-2 flex-wrap">
                              <span className="font-bold text-white font-mono">目标 #{target.id}</span>
                              <span className="px-1.5 py-0.2 text-[10px] rounded bg-indigo-500/10 text-indigo-400 border border-indigo-500/20 font-mono">
                                {target.environment}
                              </span>
                              <span className="px-1.5 py-0.2 text-[10px] rounded bg-slate-800 text-slate-300 border border-slate-700 font-mono">
                                {target.driver}
                              </span>
                              <span className={`px-2 py-0.5 rounded-full font-mono border ${healthTone(target.health.status, target.health.checkedAt)}`}>
                                {healthText(target.health)}
                              </span>
                            </div>
                            <div className="flex items-center gap-3 text-[11px] text-slate-400 font-mono flex-wrap">
                              <span>端口: :{target.port}</span>
                              <span>健康路径: {target.healthPath}</span>
                              <span>超时: {target.healthTimeoutSeconds}s</span>
                              <span>活动 release: {target.activeReleaseId ?? '无'}</span>
                            </div>
                          </div>

                          <div className="shrink-0 flex items-center gap-2">
                            <button
                              onClick={() => runHealthCheck(target.id)}
                              disabled={busyTargetId === target.id}
                              className="flex items-center gap-1.5 px-3 py-1.5 bg-emerald-600/90 hover:bg-emerald-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-medium"
                            >
                              <HeartPulse className="w-3.5 h-3.5" />
                              <span>健康检查</span>
                            </button>
                          </div>
                        </div>

                        <div className="border-t border-slate-800/70 pt-3 space-y-2">
                          {confirmingRollbackTargetId === target.id ? (
                            <div className="border border-amber-600/40 bg-amber-950/30 rounded-xl p-3 space-y-2.5">
                              <div className="flex items-start gap-2.5">
                                <AlertTriangle className="w-4 h-4 text-amber-400 shrink-0 mt-0.5" />
                                <div className="text-[11px] leading-relaxed text-amber-100 space-y-0.5">
                                  <p className="font-semibold">确认敏感操作：回滚目标 #{target.id}（第二步）</p>
                                  <p>
                                    切换到 release #{rollbackInputs[target.id]?.trim() || '—'}。服务端会校验该 release
                                    属于此目标且已通过验证（release.verified）；回滚不重建产物，直接切换并执行真实健康校验。
                                    提交以目标当前 ETag（If-Match）为条件。
                                  </p>
                                </div>
                              </div>
                              <div className="flex justify-end gap-2">
                                <button
                                  onClick={() => setConfirmingRollbackTargetId(null)}
                                  disabled={busyTargetId === target.id}
                                  className="px-3 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 rounded-lg text-xs"
                                >
                                  取消
                                </button>
                                <button
                                  onClick={() => performRollback(target)}
                                  disabled={busyTargetId === target.id}
                                  className="flex items-center gap-1.5 px-3.5 py-1.5 bg-amber-600 hover:bg-amber-500 disabled:bg-slate-800 disabled:text-slate-500 text-white font-semibold rounded-lg text-xs"
                                >
                                  <RotateCcw className="w-3.5 h-3.5" />
                                  <span>{busyTargetId === target.id ? '正在提交...' : '确认回滚'}</span>
                                </button>
                              </div>
                            </div>
                          ) : (
                            <div className="flex flex-col sm:flex-row sm:items-center gap-2">
                              <span className="text-[11px] font-mono text-slate-400 shrink-0">
                                回滚到 releaseId:
                              </span>
                              <input
                                type="text"
                                value={rollbackInputs[target.id] ?? ''}
                                onChange={(e) => setRollbackInputs(prev => ({ ...prev, [target.id]: e.target.value }))}
                                placeholder="例如 42（十进制）"
                                className="w-40 px-2.5 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-white placeholder-slate-500 focus:border-amber-500 focus:outline-none"
                              />
                              <button
                                onClick={() => requestRollbackConfirmation(target)}
                                disabled={busyTargetId === target.id}
                                className="flex items-center gap-1 px-2.5 py-1.5 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 hover:text-amber-400 rounded-lg text-xs transition-colors"
                                title="进入回滚确认；第二步提交时以目标当前 ETag（If-Match）为条件"
                              >
                                <RotateCcw className="w-3 h-3" />
                                <span>回滚</span>
                              </button>
                              <span className="text-[10px] font-mono text-slate-500">
                                回滚需二次确认；服务端校验 releaseId 属于该目标且为已验证历史。
                              </span>
                            </div>
                          )}
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>

              {/* Append-only deploy/rollback history (server records, newest first) */}
              <div className="space-y-3">
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-2">
                    <History className="w-4 h-4 text-indigo-400" />
                    <h4 className="text-xs font-bold text-white">发布历史（append-only）</h4>
                  </div>
                  <button
                    onClick={loadDeployments}
                    disabled={isLoadingDeployments}
                    className="p-1 hover:bg-slate-800 text-slate-400 hover:text-white rounded transition-colors disabled:opacity-50"
                    title="重新读取发布历史"
                  >
                    <RefreshCw className={`w-3.5 h-3.5 ${isLoadingDeployments ? 'animate-spin' : ''}`} />
                  </button>
                </div>

                {deploymentsError && (
                  <div className="p-2.5 rounded-lg text-xs font-mono bg-red-950/80 text-red-300 border border-red-800">
                    {deploymentsError}
                  </div>
                )}

                {deployments === null && !deploymentsError ? (
                  <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-6 text-center text-xs font-mono text-slate-500">
                    正在读取发布历史...
                  </div>
                ) : deployments && deployments.length === 0 ? (
                  <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-6 text-center text-xs font-mono text-slate-500 italic">
                    该项目还没有发布/回滚记录。提交一次发布任务后，记录会以服务端写入为准出现在这里。
                  </div>
                ) : (
                  <div className="space-y-2">
                    {(deployments ?? []).map(deployment => (
                      <div key={deployment.id} className="bg-slate-950 border border-slate-800 rounded-xl p-3 space-y-2">
                        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-2 text-xs">
                          <div className="flex items-center gap-2 flex-wrap min-w-0">
                            <span className="font-bold text-white font-mono">#{deployment.id}</span>
                            <DeploymentStatusBadge status={deployment.status} />
                            <span className="px-1.5 py-0.2 text-[10px] rounded bg-slate-800 text-slate-300 border border-slate-700 font-mono">
                              {deployment.operation === 'ROLLBACK' ? '回滚' : deployment.operation === 'DEPLOY' ? '发布' : deployment.operation}
                            </span>
                            <span className="text-[11px] font-mono text-slate-400">目标 #{deployment.targetId}</span>
                            <span className="px-1.5 py-0.2 text-[10px] rounded bg-indigo-500/10 text-indigo-300 border border-indigo-500/20 font-mono">
                              provenance: {deployment.provenance}
                            </span>
                          </div>
                          <span className="text-[10px] font-mono text-slate-500 shrink-0">
                            {formatUtc(deployment.createdAt)}
                          </span>
                        </div>

                        <div className="text-[11px] font-mono text-slate-400 flex flex-wrap gap-x-3 gap-y-1">
                          {deployment.release ? (
                            <>
                              <span>release #{deployment.release.id} · {deployment.release.version}</span>
                              <span className={deployment.release.verified ? 'text-emerald-300' : 'text-amber-300'}>
                                verified: {deployment.release.verified ? 'true' : 'false'}
                              </span>
                              <span className="truncate max-w-full" title={deployment.release.artifactDigest}>
                                digest {deployment.release.artifactDigest.slice(0, 23)}…
                              </span>
                            </>
                          ) : (
                            <span>release: —（保持现状或无产物）</span>
                          )}
                          {deployment.configVersionId && <span>配置版本 #{deployment.configVersionId}</span>}
                          {deployment.requestedBy && <span>请求人 {deployment.requestedBy}</span>}
                          {deployment.errorCode && <span className="text-rose-300">错误码 {deployment.errorCode}</span>}
                          {deployment.finishedAt && <span>结束于 {formatUtc(deployment.finishedAt)}</span>}
                        </div>

                        <div className="flex items-center gap-2 flex-wrap">
                          {deployment.jobId && (
                            <button
                              onClick={() => openJobLogs(deployment.jobId as string)}
                              className="flex items-center gap-1 px-2.5 py-1 bg-slate-800 hover:bg-slate-700 text-slate-300 rounded-lg text-[11px] font-mono transition-colors"
                              title="在任务日志中打开该任务的输出；任务记录里的 traceId 可用于关联审计条目"
                            >
                              <Activity className="w-3 h-3" />
                              <span>任务 #{deployment.jobId} 日志</span>
                            </button>
                          )}
                          {deployment.release && deployment.release.verified && (
                            <button
                              onClick={() => rollbackFromHistory(deployment)}
                              disabled={busyTargetId === deployment.targetId}
                              className="flex items-center gap-1 px-2.5 py-1 bg-slate-800 hover:bg-slate-700 disabled:text-slate-500 text-slate-300 hover:text-amber-400 rounded-lg text-[11px] font-mono transition-colors"
                              title="以该 release 为目标进入回滚确认（只带入 releaseId，第二步仍需显式确认）"
                            >
                              <RotateCcw className="w-3 h-3" />
                              <span>回滚到此 release</span>
                            </button>
                          )}
                        </div>
                      </div>
                    ))}
                  </div>
                )}

                <p className="text-[10px] font-mono text-slate-500 leading-relaxed">
                  历史记录为 append-only 的服务端行，release 与 digest 是不可变注册记录；界面不做乐观推断。
                  未被验证（verified: false）的 release 不提供回滚入口，服务端也会拒绝未验证 release 的回滚。
                </p>
              </div>

              <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-3 flex items-start gap-2">
                <ExternalLink className="w-3.5 h-3.5 text-slate-500 shrink-0 mt-0.5" />
                <p className="text-[11px] font-mono text-slate-500 leading-relaxed">
                  发布与回滚的任务状态、健康观测与活动 release 均以服务端记录为准；界面不做乐观推断，也不展示占位历史。
                </p>
              </div>

            </div>
          )}

          {/* TAB 7: MEMBERS & CAPABILITIES (server: ADMIN-only, If-Match = project version) */}
          {activeTab === 'members' && (
            <div className="space-y-5">

              {membersForbidden && (
                <div className="bg-amber-500/10 border border-amber-500/30 rounded-xl p-4 flex items-start gap-3">
                  <ShieldCheck className="w-5 h-5 text-amber-400 shrink-0 mt-0.5" />
                  <div className="space-y-1 text-xs">
                    <p className="font-semibold text-amber-300">服务端拒绝了成员名册读取（403）</p>
                    <p className="text-[11px] text-slate-400 leading-relaxed">
                      成员名册的读取与写入在服务端均要求 ADMIN 全局权限；当前账户不具备该权限，
                      本面板不展示任何成员数据。如需管理成员，请使用具有 ADMIN 权限的账户登录。
                    </p>
                  </div>
                </div>
              )}

              {membersError && (
                <div className="bg-red-500/10 border border-red-500/30 rounded-xl p-4 text-xs">
                  <p className="font-semibold text-red-300">成员操作失败</p>
                  <p className="text-[11px] text-slate-400 mt-1 leading-relaxed">{membersError}</p>
                </div>
              )}

              {isLoadingMembers && !members && !membersForbidden && (
                <div className="py-10 text-center text-xs font-mono text-slate-400 flex items-center justify-center gap-2">
                  <RefreshCw className="w-4 h-4 animate-spin" /> 正在读取成员名册...
                </div>
              )}

              {members && (
                <>
                  <div className="flex items-center justify-between text-[11px] font-mono text-slate-500">
                    <span>
                      名册 {members.items.length} 人 · If-Match（项目版本）{members.ifMatch}
                    </span>
                    <button
                      onClick={() => void loadMembers()}
                      disabled={isLoadingMembers}
                      className="flex items-center gap-1 text-slate-400 hover:text-white transition-colors disabled:opacity-50"
                      title="重新拉取成员名册（同时刷新 If-Match）"
                    >
                      <RefreshCw className={`w-3.5 h-3.5 ${isLoadingMembers ? 'animate-spin' : ''}`} />
                      刷新
                    </button>
                  </div>

                  {members.items.length === 0 && (
                    <p className="text-xs text-slate-500 bg-slate-950/60 border border-slate-800 rounded-xl p-4">
                      该项目没有显式成员条目。全局 ADMIN 无需成员条目即可管理项目；成员授权仅由 ADMIN 授予。
                    </p>
                  )}

                  <div className="space-y-3">
                    {members.items.map(member => {
                      const draft = memberDrafts[member.id];
                      const dirty = isMemberDirty(member);
                      const busy = busyMemberId === member.id;
                      const allowed = draft ? CAPABILITIES_BY_ROLE[draft.projectRole] : [];
                      return (
                        <div key={member.id} className="bg-slate-950 border border-slate-800 rounded-xl p-4 space-y-3">
                          <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
                            <div className="flex items-center gap-2 flex-wrap text-xs">
                              <span className="font-bold text-white font-mono">用户 #{member.userId}</span>
                              <span className="px-1.5 py-0.2 text-[10px] rounded bg-slate-800 text-slate-300 border border-slate-700 font-mono">
                                条目版本 {member.version}
                              </span>
                              {dirty && (
                                <span className="px-1.5 py-0.2 text-[10px] rounded bg-amber-500/10 text-amber-400 border border-amber-500/20 font-mono">
                                  有未保存修改
                                </span>
                              )}
                            </div>
                            <div className="flex items-center gap-2 shrink-0">
                              <select
                                value={draft?.projectRole ?? member.projectRole}
                                onChange={(e) => changeMemberRole(member.id, e.target.value as ProjectRole)}
                                disabled={busy}
                                className="px-2.5 py-1.5 bg-slate-900 border border-slate-700 rounded-lg text-xs font-mono text-white focus:border-cyan-500 focus:outline-none disabled:opacity-50"
                              >
                                <option value="VIEWER">VIEWER</option>
                                <option value="OPERATOR">OPERATOR</option>
                                <option value="MAINTAINER">MAINTAINER</option>
                              </select>
                              <button
                                onClick={() => void saveMember(member)}
                                disabled={busy || !dirty}
                                className="flex items-center gap-1.5 px-3 py-1.5 bg-cyan-600 hover:bg-cyan-500 disabled:bg-slate-800 disabled:text-slate-500 text-white rounded-lg text-xs font-medium transition-colors"
                                title={dirty ? '保存成员（If-Match = 项目版本）' : '没有需要保存的修改'}
                              >
                                <Save className="w-3.5 h-3.5" />
                                <span>{busy ? '保存中...' : '保存'}</span>
                              </button>
                            </div>
                          </div>

                          <div className="flex flex-wrap gap-2">
                            {ALL_CAPABILITIES.map(capability => {
                              const checked = draft?.capabilities.includes(capability) ?? false;
                              const permittedByRole = allowed.includes(capability);
                              return (
                                <label
                                  key={capability}
                                  className={`flex items-center gap-1.5 px-2.5 py-1.5 rounded-lg border text-[11px] font-mono transition-colors ${
                                    permittedByRole
                                      ? checked
                                        ? 'bg-cyan-500/10 border-cyan-500/40 text-cyan-300 cursor-pointer'
                                        : 'bg-slate-900 border-slate-700 text-slate-400 cursor-pointer hover:border-slate-500'
                                      : 'bg-slate-950 border-slate-800 text-slate-600 cursor-not-allowed'
                                  }`}
                                  title={
                                    permittedByRole
                                      ? '切换授权（服务端最终校验）'
                                      : `${draft?.projectRole ?? member.projectRole} 角色下服务端不允许该能力`
                                  }
                                >
                                  <input
                                    type="checkbox"
                                    checked={checked}
                                    disabled={busy || !permittedByRole}
                                    onChange={() => toggleMemberCapability(member.id, capability)}
                                    className="sr-only"
                                  />
                                  <span
                                    className={`w-2 h-2 rounded-sm border ${
                                      checked ? 'bg-cyan-400 border-cyan-400' : 'border-slate-600'
                                    }`}
                                  ></span>
                                  {CAPABILITY_LABELS[capability]}
                                </label>
                              );
                            })}
                          </div>
                        </div>
                      );
                    })}
                  </div>

                  <div className="bg-slate-950/40 border border-slate-800 rounded-xl p-3 flex items-start gap-2">
                    <ShieldCheck className="w-3.5 h-3.5 text-slate-500 shrink-0 mt-0.5" />
                    <p className="text-[11px] font-mono text-slate-500 leading-relaxed">
                      角色与能力的兼容规则由服务端裁决（VIEWER 不持有能力；OPERATOR 仅“使用秘密”；MAINTAINER 可持有全部）。
                      保存以项目版本作为 If-Match：名册被其他会话变更时返回 412，界面会重新拉取而非覆盖。
                    </p>
                  </div>
                </>
              )}
            </div>
          )}

        </div>

      </div>
    </div>
  );
};
