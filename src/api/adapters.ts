/**
 * Adapters from contract views (src/api/types.ts) to the UI model (src/types.ts).
 *
 * The UI model predates the contract; keeping the mapping in one place lets the
 * existing components render real authorized data without inventing fields the
 * backend does not have (paths stay relative, unknown values stay unknown).
 */

import type { EcosystemType, PortalConfig, ProcessInfo, Project, ProjectScript } from '../types';
import type { InstanceView, PortalView as ApiPortalView, ProjectView, ScriptView } from './types';

const ECOSYSTEMS: EcosystemType[] = [
  'nodejs',
  'python',
  'go',
  'rust',
  'docker',
  'java',
  'static',
  'unknown',
];

export function toEcosystem(value: string | null | undefined): EcosystemType {
  const normalized = (value ?? '').toLowerCase();
  return ECOSYSTEMS.includes(normalized as EcosystemType) ? (normalized as EcosystemType) : 'unknown';
}

export function toScript(script: ScriptView): ProjectScript {
  return {
    id: script.id,
    name: script.displayName || script.name,
    command: script.displayCommand,
    description: script.name,
    enabled: script.enabled && !script.archived,
    currentVersionId: script.currentVersionId,
  };
}

export function toPortalConfig(portal: ApiPortalView | null | undefined): PortalConfig | undefined {
  if (!portal) {
    return undefined;
  }
  // accessLevel is server-owned; only values the UI model actually knows are
  // surfaced, anything else stays undefined instead of being cast blindly.
  const accessLevel: PortalConfig['accessLevel'] =
    portal.accessLevel === 'public' || portal.accessLevel === 'internal' || portal.accessLevel === 'admin'
      ? portal.accessLevel
      : undefined;
  return {
    portalTitle: portal.title ?? undefined,
    portalDescription: portal.description ?? undefined,
    category: (portal.category as PortalConfig['category']) || 'other',
    iconType: portal.iconType ?? undefined,
    externalUrl: portal.externalUrl ?? undefined,
    docUrl: portal.docUrl ?? undefined,
    isPublished: portal.published,
    accessLevel,
    customBadge: portal.badge ?? undefined,
    version: portal.version,
  };
}

/** Status is only ever derived from observed instances, never inferred. */
export function toProcessInfo(instances: InstanceView[]): ProcessInfo {
  const active =
    instances.find((instance) => instance.status === 'RUNNING') ??
    instances.find((instance) => instance.status === 'STARTING') ??
    instances.find((instance) => instance.status === 'STOPPING' || instance.status === 'FAILED' || instance.status === 'UNKNOWN');

  if (!active) {
    return { status: 'idle' };
  }
  const status: ProcessInfo['status'] =
    active.status === 'RUNNING'
      ? 'running'
      : active.status === 'STARTING'
        ? 'starting'
        : active.status === 'FAILED'
          ? 'error'
          : 'idle';
  return {
    status,
    instanceId: active.instanceId,
    startedAt: active.startedAt ?? undefined,
    port: active.port ?? undefined,
    lastCommand: undefined,
    cpuUsage: undefined,
    memoryUsage: undefined,
  };
}

export function toProject(view: ProjectView, instances: InstanceView[] = []): Project {
  const scripts = view.scripts.filter((script) => !script.archived).map(toScript);
  const process = toProcessInfo(instances);
  return {
    id: view.id,
    rootId: view.rootId,
    name: view.name,
    path: view.relativePath,
    ecosystem: toEcosystem(view.ecosystem),
    framework: view.framework ?? undefined,
    description: view.description ?? undefined,
    version: view.detectedVersion ?? undefined,
    gitBranch: view.gitBranch ?? undefined,
    gitRepo: undefined,
    tags: view.tags ?? [],
    scripts,
    process,
    port: process.port,
    detectedFiles: [],
    lastAccessed: view.lastScannedAt ?? undefined,
    isFavorite: view.isFavorite,
    envVars: undefined,
    portalConfig: toPortalConfig(view.portalConfig),
    editVersion: view.version,
  };
}
