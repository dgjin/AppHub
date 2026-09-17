/**
 * Contract types for the /api/v1 backend.
 *
 * Field names and shapes mirror the frozen contract
 * (docs/contracts/openapi.yaml, docs/contracts/http-api.md): identifiers are
 * decimal strings, timestamps are UTC ISO 8601 strings, and every list is a
 * page of {items,page,size,total} with page starting at 0.
 */

export interface ProblemDetail {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  instance?: string;
  code?: string;
  traceId?: string;
}

export interface Page<T> {
  items: T[];
  page: number;
  size: number;
  total: number;
}

export interface UserSummary {
  id: string;
  username: string;
  displayName: string;
  globalRole: string;
}

export interface CsrfToken {
  token: string;
  headerName: string;
}

export interface ScriptView {
  id: string;
  projectId: string;
  name: string;
  displayName: string;
  displayCommand: string;
  enabled: boolean;
  archived: boolean;
  version: number;
  currentVersionId: string;
}

export interface ScriptDefinitionView {
  executable: string;
  argsTemplate: unknown;
  parameterSchema: unknown;
  cwdRelativePath: string | null;
  kind: string;
  sensitiveCategory: string;
  timeoutSeconds: number;
  sourceFile: string | null;
}

export interface ScriptVersionView {
  id: string;
  projectId: string;
  scriptId: string;
  versionNo: number;
  definition: ScriptDefinitionView;
  manifestDigest: string;
  createdBy: string;
  createdAt: string;
}

export interface PortalView {
  title: string | null;
  description: string | null;
  category: string | null;
  iconType: string | null;
  externalUrl: string | null;
  docUrl: string | null;
  published: boolean;
  accessLevel: string | null;
  badge: string | null;
  version: number;
}

export interface ProjectView {
  id: string;
  rootId: string;
  name: string;
  relativePath: string;
  ecosystem: string;
  framework: string | null;
  description: string | null;
  version: number;
  detectedVersion: string | null;
  gitBranch: string | null;
  tags: string[];
  scripts: ScriptView[];
  isFavorite: boolean;
  archived: boolean;
  scanStatus: string | null;
  lastScannedAt: string | null;
  portalConfig: PortalView | null;
}

export interface PortalApp {
  projectId: string;
  name: string;
  portal: PortalView;
  isFavorite: boolean;
}

/** Portal targets are project entries or hand-registered apps; both use decimal-string ids. */
export type TargetKind = 'PROJECT' | 'CUSTOM_APP';

/**
 * One ADMIN-registered portal entry. `category` is a trimmed free-text label
 * (empty when unset), `iconUrl` exists only while iconType is URL, and uploaded
 * icon bytes are served by the icon endpoint - never inlined in this view.
 */
export interface CustomApp {
  id: string;
  name: string;
  description: string;
  url: string;
  category: string;
  iconType: 'AUTO' | 'URL' | 'UPLOAD';
  iconUrl: string | null;
  version: number;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

/** Post-operation like state for one target, as observed by the server. */
export interface LikeStateView {
  targetKind: TargetKind;
  targetId: string;
  likeCount: number;
  likedByMe: boolean;
}

/** Server-side counters for one currently visible target; myLastVisitedAt is null before the first open. */
export interface PortalInteraction {
  targetKind: TargetKind;
  targetId: string;
  likeCount: number;
  likedByMe: boolean;
  visitCount: number;
  myVisitCount: number;
  myLastVisitedAt: string | null;
}

export interface PortalInteractionList {
  items: PortalInteraction[];
}

export interface TargetHealth {
  status: string;
  checkedAt: string | null;
  latencyMs: number | null;
  errorCode: string | null;
}

export interface TargetView {
  id: string;
  projectId: string;
  environment: string;
  driver: string;
  buildScriptVersionId: string;
  startScriptVersionId: string;
  artifactPath: string;
  port: number;
  healthPath: string;
  healthTimeoutSeconds: number;
  version: number;
  etag: string;
  activeReleaseId: string | null;
  health: TargetHealth;
}

export interface TargetList {
  items: TargetView[];
  version: number;
}

export interface HealthView {
  status: string;
  checkedAt: string | null;
  latencyMs: number | null;
  errorCode: string | null;
}

export interface InstanceView {
  instanceId: string;
  projectId: string;
  targetId: string;
  jobId: string;
  startedBy: string;
  status: string;
  desiredState: string;
  startedAt: string;
  port: number | null;
  lastObservedAt: string | null;
  health: HealthView;
  version: number;
}

export interface FileView {
  relativePath: string;
  content: string;
  etag: string;
  editable: boolean;
}

export interface TaskAccepted {
  jobId: string;
  status: string;
}

/** Measured cleanup outcome only; a planned-but-unexecuted cleanup stays null, never a fabricated result. */
export interface CleanupItemResultView {
  itemNo: number;
  status: string;
  removedBytes: number | null;
  errorCode: string | null;
}

export interface CleanupResultView {
  items: CleanupItemResultView[];
  removedBytes: number | null;
}

/**
 * One queued or observed unit of work. Status, exitCode and errorCode are the
 * stored observations of what actually happened; a queued job is not success.
 * traceId is the request trace shared with the audit record.
 */
export interface JobView {
  id: string;
  projectId: string | null;
  rootId: string;
  targetId: string | null;
  type: string;
  status: string;
  scriptId: string | null;
  scriptVersionId: string | null;
  buildScriptVersionId: string | null;
  startScriptVersionId: string | null;
  configVersionId: string | null;
  cleanupPlanId: string | null;
  requestedBy: string;
  requestedAt: string;
  startedAt: string | null;
  finishedAt: string | null;
  exitCode: number | null;
  errorCode: string | null;
  traceId: string;
  cancelRequested: boolean;
  cleanupResult: CleanupResultView | null;
}

/** Immutable artifact registration; artifactDigest is `sha256:<hex>`, never a path. */
export interface ReleaseView {
  id: string;
  projectId: string;
  targetId: string;
  version: string;
  sourceRevision: string;
  artifactDigest: string;
  buildScriptVersionId: string;
  startScriptVersionId: string;
  configVersionId: string;
  createdAt: string;
  verified: boolean;
}

/**
 * One append-only deploy/rollback attempt. provenance is `native` for rows of
 * this system; legacy-unverified history lives only in archive records.
 */
export interface DeploymentView {
  id: string;
  projectId: string;
  targetId: string;
  jobId: string | null;
  serviceInstanceId: string | null;
  releaseId: string | null;
  release: ReleaseView | null;
  configVersionId: string | null;
  status: string;
  operation: string;
  provenance: string;
  requestedBy: string | null;
  createdAt: string | null;
  finishedAt: string | null;
  errorCode: string | null;
}

export interface LogChunk {
  jobId: string;
  text: string;
  nextCursor: string | null;
  eof: boolean;
  truncated: boolean;
  returnedBytes: number;
}

/** Non-secret scalar; the server rejects objects, masks (e.g. `****`) and placeholders. */
export type PlainValue = string | number | boolean;

/**
 * Structured secret metadata inside a config version: the pinned exact version
 * id, never a value and never a mask that could be written back as one.
 */
export interface SecretReferenceView {
  state: 'SET';
  secretVersionId: string;
}

/** `keep` has no payload; `set`/`delete` of a reference require SECRET_MANAGE. */
export type ConfigFieldChange =
  | { op: 'keep' }
  | { op: 'set'; value: PlainValue }
  | { op: 'delete' };

export type ConfigSecretChange =
  | { op: 'keep' }
  | { op: 'set'; secretVersionId: string }
  | { op: 'delete' };

export interface ConfigCreateInput {
  relativePath: string;
  /** 0 at first creation, else the aggregate version the draft was read with. */
  baseVersion: number;
  fields: Record<string, ConfigFieldChange>;
  secrets: Record<string, ConfigSecretChange>;
}

export interface ConfigVersionView {
  id: string;
  projectId: string;
  configId: string;
  relativePath: string;
  versionNo: number;
  fields: Record<string, PlainValue>;
  secrets: Record<string, SecretReferenceView>;
  contentDigest: string;
  createdAt: string;
}

/**
 * GET /projects/{id}/config-versions page. The list is scoped to one relative
 * path (required query parameter); configId/currentVersionId/version describe
 * the stable config head at that path.
 */
export interface ConfigVersionPageView {
  items: ConfigVersionView[];
  page: number;
  size: number;
  total: number;
  configId: string;
  currentVersionId: string | null;
  version: number;
}

export interface RootView {
  id: string;
  name: string;
  canonicalPath: string;
  enabled: boolean;
  createdBy: string;
  version: number;
}

export type ProjectRole = 'VIEWER' | 'OPERATOR' | 'MAINTAINER';

export type Capability =
  | 'SECRET_USE'
  | 'SECRET_MANAGE'
  | 'SECRET_REVEAL'
  | 'DEPLOY_NONPROD'
  | 'DEPLOY_PROD'
  | 'CLEANUP';

export interface MemberView {
  id: string;
  projectId: string;
  userId: string;
  projectRole: ProjectRole;
  capabilities: Capability[];
  version: number;
}

export interface MemberList {
  items: MemberView[];
  version: number;
}

/** Secret metadata only: never a value, ciphertext or plaintext digest. */
export interface SecretMeta {
  id: string;
  name: string;
  /** Aggregate CAS version, used as baseVersion in a PUT. */
  version: number;
  currentVersionId: string | null;
  state: 'SET' | 'DELETED';
}

export interface SecretPageView {
  items: SecretMeta[];
  page: number;
  size: number;
  total: number;
}

export interface CleanupPlanItemView {
  itemNo: number;
  target: string;
  relativePath: string;
  objectIdentity: string;
  stateDigest: string | null;
  referencedVersions: string[];
  estimatedBytes: number | null;
  errorCode: string | null;
}

export interface CleanupPlanView {
  planId: string;
  projectId: string;
  version: string;
  createdBy: string;
  createdAt: string;
  expiresAt: string;
  items: CleanupPlanItemView[];
  estimatedBytes: number | null;
}

/** Read-only endpoint names used by the audit trail; the value set is server-owned. */
export type AuditAction = string;

export interface AuditEventView {
  id: string;
  actorId: string | null;
  projectId: string | null;
  action: AuditAction;
  targetType: string;
  targetId: string | null;
  result: string;
  detail: string | null;
  traceId: string | null;
  createdAt: string;
}

/**
 * POST /ai/explanations reply. `text` is untrusted advice rendered as text only and
 * never executed; `contextTruncated` reports that the derived log context was cut by
 * the server-side byte bound; `traceId` matches the audit record of the call.
 */
export interface ExplanationView {
  projectId: string;
  text: string;
  createdAt: string;
  traceId: string;
  contextTruncated: boolean;
}
