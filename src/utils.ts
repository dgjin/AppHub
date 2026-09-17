import { EcosystemType } from './types';

export function getEcosystemColor(ecosystem: EcosystemType): {
  bg: string;
  text: string;
  border: string;
  badge: string;
  iconBg: string;
} {
  switch (ecosystem) {
    case 'nodejs':
      return {
        bg: 'bg-emerald-500/10',
        text: 'text-emerald-400',
        border: 'border-emerald-500/30',
        badge: 'bg-emerald-500/20 text-emerald-300 border-emerald-500/40',
        iconBg: 'bg-emerald-500/20 text-emerald-400'
      };
    case 'python':
      return {
        bg: 'bg-sky-500/10',
        text: 'text-sky-400',
        border: 'border-sky-500/30',
        badge: 'bg-sky-500/20 text-sky-300 border-sky-500/40',
        iconBg: 'bg-sky-500/20 text-sky-400'
      };
    case 'go':
      return {
        bg: 'bg-cyan-500/10',
        text: 'text-cyan-400',
        border: 'border-cyan-500/30',
        badge: 'bg-cyan-500/20 text-cyan-300 border-cyan-500/40',
        iconBg: 'bg-cyan-500/20 text-cyan-400'
      };
    case 'rust':
      return {
        bg: 'bg-amber-500/10',
        text: 'text-amber-400',
        border: 'border-amber-500/30',
        badge: 'bg-amber-500/20 text-amber-300 border-amber-500/40',
        iconBg: 'bg-amber-500/20 text-amber-400'
      };
    case 'docker':
      return {
        bg: 'bg-blue-500/10',
        text: 'text-blue-400',
        border: 'border-blue-500/30',
        badge: 'bg-blue-500/20 text-blue-300 border-blue-500/40',
        iconBg: 'bg-blue-500/20 text-blue-400'
      };
    case 'java':
      return {
        bg: 'bg-red-500/10',
        text: 'text-red-400',
        border: 'border-red-500/30',
        badge: 'bg-red-500/20 text-red-300 border-red-500/40',
        iconBg: 'bg-red-500/20 text-red-400'
      };
    default:
      return {
        bg: 'bg-slate-500/10',
        text: 'text-slate-400',
        border: 'border-slate-500/30',
        badge: 'bg-slate-500/20 text-slate-300 border-slate-500/40',
        iconBg: 'bg-slate-500/20 text-slate-400'
      };
  }
}

export function formatBytes(bytes: number, decimals = 2) {
  if (bytes === 0) return '0 Bytes';
  const k = 1024;
  const dm = decimals < 0 ? 0 : decimals;
  const sizes = ['Bytes', 'KB', 'MB', 'GB', 'TB'];
  const i = Math.floor(Math.log(bytes) / Math.log(k));
  return parseFloat((bytes / Math.pow(k, i)).toFixed(dm)) + ' ' + sizes[i];
}

/** Shape shared by TargetView.health and InstanceView.health. */
export interface HealthLike {
  status: string;
  checkedAt: string | null;
  latencyMs: number | null;
  errorCode: string | null;
}

/** Tone for a health chip; "never checked" is its own honest state. */
export function healthTone(status: string | null | undefined, checkedAt: string | null | undefined): string {
  if (!checkedAt) {
    return 'text-slate-400 bg-slate-900 border-slate-700';
  }
  const normalized = (status ?? '').toUpperCase();
  if (normalized === 'HEALTHY' || normalized === 'UP' || normalized === 'OK') {
    return 'text-emerald-300 bg-emerald-950/70 border-emerald-600/40';
  }
  if (normalized === 'UNHEALTHY' || normalized === 'DOWN' || normalized === 'FAILED') {
    return 'text-rose-300 bg-rose-950/70 border-rose-600/40';
  }
  return 'text-amber-300 bg-amber-950/70 border-amber-600/40';
}

export function healthText(health: HealthLike | null | undefined): string {
  if (!health || !health.checkedAt) {
    return '尚未检查';
  }
  const latency = health.latencyMs != null ? ` · ${health.latencyMs}ms` : '';
  const error = health.errorCode ? ` · ${health.errorCode}` : '';
  return `${health.status}${latency}${error}`;
}
