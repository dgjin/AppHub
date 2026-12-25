/**
 * Typed endpoint functions for /api/v1.
 *
 * Only endpoints that exist in the backend today are listed here; the UI must
 * show an honest "not available yet" state instead of calling anything else.
 * Task submissions always carry an Idempotency-Key, and aggregate edits carry
 * the If-Match value they were read with.
 */

import { API_BASE, newIdempotencyKey, request, requestWithResponse } from './client';
import type {
  Capability,
  CleanupPlanView,
  ConfigCreateInput,
  ConfigVersionPageView,
  ConfigVersionView,
  CustomApp,
  DeploymentView,
  ExplanationView,
  FileView,
  InstanceView,
  JobView,
  LikeStateView,
  LogChunk,
  MemberList,
  MemberView,
  Page,
  PortalInteractionList,
  PortalView,
  ProjectRole,
  ProjectView,
  RootView,
  ScriptVersionView,
  ScriptView,
  SecretPageView,
  TargetList,
  TaskAccepted,
  UserSummary,
} from './types';

export { request as apiRequest } from './client';
export type { RequestOptions } from './client';

export type ProjectListQuery = {
  page?: number;
  size?: number;
  q?: string;
  ecosystem?: string;
  status?: string;
  favorite?: boolean;
  rootId?: number;
  sort?: string;
  direction?: 'asc' | 'desc';
};

export interface PortalInput {
  title: string;
  description: string | null;
  category: string | null;
  iconType: string | null;
  externalUrl: string | null;
  docUrl: string | null;
  published: boolean;
  badge: string | null;
  version: number;
}

export interface ExecuteInput {
  scriptId: string;
  scriptVersionId?: string | null;
  configVersionId?: string | null;
  parameters: Record<string, unknown>;
}

export interface DeployInput {
  targetId: string;
  version: string;
  configVersionId: string;
}

export const api = {
  auth: {
    me: () => request<UserSummary>('GET', '/auth/me'),
  },

  projects: {
    list: (query: ProjectListQuery = {}) => request<Page<ProjectView>>('GET', '/projects', { query }),
    get: (projectId: string) => requestWithResponse<ProjectView>('GET', `/projects/${projectId}`),
    members: (projectId: string) =>
      requestWithResponse<MemberList>('GET', `/projects/${projectId}/members`),
    setMember: (
      projectId: string,
      input: { userId: string; projectRole: ProjectRole; capabilities: Capability[] },
      etag: string,
    ) =>
      requestWithResponse<MemberView>('PUT', `/projects/${projectId}/members`, {
        body: input,
        ifMatch: etag,
      }),
    archive: (projectId: string, etag: string) =>
      request<void>('POST', `/projects/${projectId}/archive`, { ifMatch: etag }),
    setFavorite: (projectId: string, favorite: boolean) =>
      request<{ favorite: boolean }>('PUT', `/projects/${projectId}/favorite`, { body: { favorite } }),
    setTags: (projectId: string, tags: string[], etag: string) =>
      requestWithResponse<{ tags: string[] }>('PUT', `/projects/${projectId}/tags`, {
        body: { tags },
        ifMatch: etag,
      }),
    portal: (projectId: string) => request<PortalView>('GET', `/projects/${projectId}/portal`),
    savePortal: (projectId: string, input: PortalInput, etag: string) =>
      requestWithResponse<PortalView>('PUT', `/projects/${projectId}/portal`, {
        body: input,
        ifMatch: etag,
      }),
    targets: (projectId: string) => request<TargetList>('GET', `/projects/${projectId}/targets`),
    instances: (projectId: string, page = 0, size = 20) =>
      request<Page<InstanceView>>('GET', `/projects/${projectId}/instances`, { query: { page, size } }),
    scripts: (projectId: string, page = 0, size = 50) =>
      request<Page<ScriptView>>('GET', `/projects/${projectId}/scripts`, { query: { page, size } }),
    scriptVersion: (projectId: string, scriptId: string, versionId: string) =>
      request<ScriptVersionView>('GET', `/projects/${projectId}/scripts/${scriptId}/versions/${versionId}`),
    /** The list endpoint requires the exact root-relative config path. */
    configVersions: (projectId: string, relativePath: string, page = 0, size = 50) =>
      request<ConfigVersionPageView>('GET', `/projects/${projectId}/config-versions`, {
        query: { relativePath, page, size },
      }),
    /** Immutable metadata for one exact version; secrets stay as references. */
    configVersion: (projectId: string, configVersionId: string) =>
      request<ConfigVersionView>('GET', `/projects/${projectId}/config-versions/${configVersionId}`),
    /** Atomic CAS via baseVersion (0 at first creation); no partial saves. */
    createConfigVersion: (projectId: string, input: ConfigCreateInput) =>
      request<ConfigVersionView>('POST', `/projects/${projectId}/config-versions`, { body: input }),
    /** Secret metadata only: names, state and currentVersionId, never a value. */
    secrets: (projectId: string, page = 0, size = 50) =>
      request<SecretPageView>('GET', `/projects/${projectId}/secrets`, { query: { page, size } }),
  },

  roots: {
    list: (page = 0, size = 50) => request<Page<RootView>>('GET', '/roots', { query: { page, size } }),
    create: (input: { name: string; path: string }) =>
      request<RootView>('POST', '/roots', { body: input }),
    scan: (rootId: string) =>
      request<TaskAccepted>('POST', `/roots/${rootId}/scans`, { idempotencyKey: newIdempotencyKey() }),
  },

  files: {
    read: (projectId: string, relativePath: string) =>
      request<FileView>('GET', `/projects/${projectId}/files`, { query: { relativePath } }),
    write: (projectId: string, relativePath: string, content: string, etag: string) =>
      request<FileView>('PUT', `/projects/${projectId}/files`, {
        body: { relativePath, content },
        ifMatch: etag,
      }),
  },

  jobs: {
    runService: (projectId: string, input: ExecuteInput) =>
      request<TaskAccepted>('POST', `/projects/${projectId}/runs`, {
        body: input,
        idempotencyKey: newIdempotencyKey(),
      }),
    runCommand: (projectId: string, input: ExecuteInput) =>
      request<TaskAccepted>('POST', `/projects/${projectId}/commands`, {
        body: input,
        idempotencyKey: newIdempotencyKey(),
      }),
    /**
     * Authorized task page. Root scans appear only for administrators; the
     * server's total never counts hidden projects. sort/direction are the
     * contract's own parameters (defaults: requestedAt asc).
     */
    list: (
      query: {
        projectId?: string;
        status?: string;
        sort?: 'id' | 'requestedAt';
        direction?: 'asc' | 'desc';
        page?: number;
        size?: number;
      } = {},
    ) => request<Page<JobView>>('GET', '/jobs', { query }),
    get: (jobId: string) => request<JobView>('GET', `/jobs/${jobId}`),
    logs: (jobId: string, cursor?: string | null) =>
      request<LogChunk>('GET', `/jobs/${jobId}/logs`, { query: { cursor: cursor ?? undefined } }),
  },

  targets: {
    healthCheck: (targetId: string) =>
      request<TaskAccepted>('POST', `/targets/${targetId}/health-checks`, {
        idempotencyKey: newIdempotencyKey(),
      }),
    rollback: (targetId: string, releaseId: string, targetEtag: string) =>
      request<TaskAccepted>('POST', `/targets/${targetId}/rollbacks`, {
        body: { releaseId },
        ifMatch: targetEtag,
        idempotencyKey: newIdempotencyKey(),
      }),
  },

  /**
   * Runtime stop for one observed instance: no body, the server resolves the
   * instance's project and target and freezes the stop payload itself. Only
   * the runner's confirmed signal records the instance as stopped.
   */
  instances: {
    stop: (instanceId: string) =>
      request<TaskAccepted>('POST', `/instances/${instanceId}/stop`, {
        idempotencyKey: newIdempotencyKey(),
      }),
  },

  deployments: {
    submit: (projectId: string, input: DeployInput, targetEtag: string) =>
      request<TaskAccepted>('POST', `/projects/${projectId}/deployments`, {
        body: input,
        ifMatch: targetEtag,
        idempotencyKey: newIdempotencyKey(),
      }),
    /** Append-only history, newest first; the embedded release is immutable metadata. */
    list: (projectId: string, query: { targetId?: string; page?: number; size?: number } = {}) =>
      request<Page<DeploymentView>>('GET', `/projects/${projectId}/deployments`, { query }),
  },

  cleanup: {
    createPlan: (projectId: string, targets: string[]) =>
      request<CleanupPlanView>('POST', `/projects/${projectId}/cleanup-plans`, { body: { targets } }),
    getPlan: (projectId: string, planId: string) =>
      request<CleanupPlanView>('GET', `/projects/${projectId}/cleanup-plans/${planId}`),
    confirm: (projectId: string, planId: string, version: string) =>
      request<TaskAccepted>('POST', `/projects/${projectId}/cleanups`, {
        body: { planId, version },
        idempotencyKey: newIdempotencyKey(),
      }),
  },

  /**
   * Unified portal surface: hand-registered apps (ADMIN writes, shared reads),
   * real visit rows, idempotent likes and the caller-scoped interaction
   * aggregates the portal renders.
   */
  portal: {
    interactions: () => request<PortalInteractionList>('GET', '/portal/interactions'),
    recordProjectVisit: (projectId: string) => request<void>('POST', `/portal/visits/projects/${projectId}`),
    recordCustomAppVisit: (customAppId: string) =>
      request<void>('POST', `/portal/visits/custom-apps/${customAppId}`),
    setProjectLike: (projectId: string, liked: boolean) =>
      request<LikeStateView>('PUT', `/portal/likes/projects/${projectId}`, { body: { liked } }),
    setCustomAppLike: (customAppId: string, liked: boolean) =>
      request<LikeStateView>('PUT', `/portal/likes/custom-apps/${customAppId}`, { body: { liked } }),
    customApps: {
      list: (category?: string, page = 0, size = 100) =>
        request<Page<CustomApp>>('GET', '/portal/custom-apps', { query: { category, page, size } }),
      create: (input: CustomAppWriteInput) =>
        requestWithResponse<CustomApp>('POST', '/portal/custom-apps', { body: input }),
      /** The body version must equal the If-Match value; a mismatch is 409, a stale header 412. */
      update: (customAppId: string, input: CustomAppWriteInput, version: number, etag: string) =>
        requestWithResponse<CustomApp>('PUT', `/portal/custom-apps/${customAppId}`, {
          body: { ...input, version },
          ifMatch: etag,
        }),
      remove: (customAppId: string, etag: string) =>
        request<void>('DELETE', `/portal/custom-apps/${customAppId}`, { ifMatch: etag }),
      /** Raw image bytes; the declared type must be in the five-type contract whitelist. */
      uploadIcon: (customAppId: string, data: Blob, contentType: string, etag: string) =>
        requestWithResponse<CustomApp>('PUT', `/portal/custom-apps/${customAppId}/icon`, {
          rawBody: { data, contentType },
          ifMatch: etag,
        }),
      /** Same-origin icon path; the version query re-reads after an upload (responses are no-store). */
      iconPath: (customAppId: string, version: number) =>
        `${API_BASE}/portal/custom-apps/${customAppId}/icon?v=${version}`,
    },
  },

  ai: {
    /**
     * One bounded, redacted explanation. The body is exactly the contract's
     * {projectId, prompt, jobId?}; the server derives the context itself, so no
     * logs, paths or secrets are ever sent from the browser.
     */
    explain: (projectId: string, prompt: string, jobId?: string | null) =>
      request<ExplanationView>('POST', '/ai/explanations', {
        body: jobId ? { projectId, prompt, jobId } : { projectId, prompt },
      }),
  },
};

/** Contract bound for uploaded icon bytes (512 KiB). */
export const ICON_MAX_BYTES = 524288;

/**
 * Contract whitelist for icon uploads, keyed by file extension; null when the
 * extension is not one of the five accepted image types. The server still
 * magic-checks the bytes against the declared type.
 */
export function iconUploadContentType(file: File): string | null {
  switch (file.name.toLowerCase().split('.').pop() ?? '') {
    case 'png':
      return 'image/png';
    case 'jpg':
    case 'jpeg':
      return 'image/jpeg';
    case 'gif':
      return 'image/gif';
    case 'webp':
      return 'image/webp';
    case 'ico':
      return 'image/x-icon';
    default:
      return null;
  }
}

/**
 * A hand-registered app write, exactly as the contract accepts it. `category`
 * is a trimmed label (empty means absent); `iconType` only ever carries
 * AUTO/URL - UPLOAD cannot be declared in a body, and an omitted iconType on
 * an update keeps the current icon state.
 */
export interface CustomAppWriteInput {
  name: string;
  description: string;
  url: string;
  category?: string;
  iconType?: 'AUTO' | 'URL';
  iconUrl?: string;
}
