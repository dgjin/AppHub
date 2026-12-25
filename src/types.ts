export type EcosystemType = 
  | 'nodejs' 
  | 'python' 
  | 'go' 
  | 'rust' 
  | 'docker' 
  | 'java' 
  | 'static' 
  | 'unknown';

export interface ProjectScript {
  id: string;
  name: string;
  command: string;
  description?: string;
  type?: 'npm' | 'python' | 'go' | 'cargo' | 'docker' | 'make' | 'custom';
  /** Registered scripts only: whether execution is currently allowed. */
  enabled?: boolean;
  /** Pinned version resolved at enqueue time when omitted. */
  currentVersionId?: string;
}

export interface ProcessInfo {
  /** The observed instance behind this status; the stop action names exactly this instance. */
  instanceId?: string;
  pid?: number;
  status: 'running' | 'idle' | 'error' | 'starting';
  startedAt?: string;
  port?: number;
  lastCommand?: string;
  cpuUsage?: number;
  memoryUsage?: number;
}

export interface PortalConfig {
  portalTitle?: string;
  portalDescription?: string;
  category: 'ai' | 'frontend' | 'backend' | 'infra' | 'tools' | 'other';
  iconType?: string;
  externalUrl?: string;
  docUrl?: string;
  healthPath?: string;
  isPublished: boolean;
  accessLevel?: 'public' | 'internal' | 'admin';
  customBadge?: string;
  /** Server-side aggregate version; required as the If-Match base when saving. */
  version?: number;
}

// P5-07: the pre-migration deployment/terminal-history/cache models were deleted;
// real deployment facts now come exclusively from the contract views (src/api/types.ts).

export interface Project {
  id: string;
  name: string;
  /** Display-only project path relative to its registered root. */
  path: string;
  ecosystem: EcosystemType;
  framework?: string;
  description?: string;
  version?: string;
  gitBranch?: string;
  gitRepo?: string;
  tags: string[];
  scripts: ProjectScript[];
  process: ProcessInfo;
  port?: number;
  detectedFiles: string[];
  lastAccessed?: string;
  isFavorite?: boolean;
  envVars?: Record<string, string>;
  portalConfig?: PortalConfig;
  /** Registered root id; used when the root registration UI lands. */
  rootId?: string;
  /** Aggregate version used as the If-Match base for project-level edits. */
  editVersion?: number;
}

// P5-07: legacy log/activity/system/terminal/cache models were removed together with the
// pre-migration flows they described; nothing in the browser reads them any longer.
