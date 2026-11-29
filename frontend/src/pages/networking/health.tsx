import { StatusIndicator } from '@enterprise-ui/react';
import type { ComponentHealth, ComponentStatus } from '../../services/types';

type Tone = 'neutral' | 'information' | 'success' | 'warning' | 'error';

export function healthTone(h: ComponentHealth | undefined): Tone {
  switch (h) {
    case 'HEALTHY': return 'success';
    case 'DEGRADED': return 'warning';
    case 'UNAVAILABLE': return 'error';
    default: return 'neutral';
  }
}

const HEALTH_LABEL: Record<ComponentHealth, string> = { HEALTHY: 'Healthy', DEGRADED: 'Degraded', UNAVAILABLE: 'Unavailable', DISABLED: 'Disabled' };

export function HealthIndicator({ status, label }: { status?: ComponentStatus; label?: string }) {
  if (!status) return null;
  return <StatusIndicator tone={healthTone(status.health)}>{label ?? HEALTH_LABEL[status.health]}</StatusIndicator>;
}

/** DNS record and proxy route states. */
export function recordTone(status: string): Tone {
  switch (status) {
    case 'ACTIVE': case 'READY': case 'EXTERNAL': case 'ONLINE': return 'success';
    case 'MANUAL': return 'information';
    case 'CONFLICT': case 'DEGRADED': case 'PENDING': return 'warning';
    case 'ERROR': case 'UNAVAILABLE': case 'OFFLINE': return 'error';
    default: return 'neutral';
  }
}

export const RECORD_LABEL: Record<string, string> = {
  ACTIVE: 'Active', MANUAL: 'Manual', CONFLICT: 'Conflict', ERROR: 'Error', PENDING: 'Pending', EXTERNAL: 'Existing',
  NONE: 'Not created', DISABLED: 'Disabled', READY: 'Ready', DEGRADED: 'Degraded', UNAVAILABLE: 'Not available',
};

export function StateIndicator({ state }: { state: string }) {
  return <StatusIndicator tone={recordTone(state)}>{RECORD_LABEL[state] ?? state}</StatusIndicator>;
}

/** Client-side mirror of the server's hostname rules, for immediate feedback (the server validates again). */
export function serverHostnameProblem(h: string): string | null {
  if (!h) return null;
  if (h !== h.toLowerCase()) return 'Use lowercase letters.';
  if (/\s/.test(h)) return 'No spaces.';
  if (h.includes('_')) return 'No underscores.';
  if (h.includes('.')) return 'Just the name, such as saturn, without a domain.';
  if (h.length > 63) return 'At most 63 characters.';
  if (!/^[a-z0-9]([a-z0-9-]*[a-z0-9])?$/.test(h)) return 'Only a-z, 0-9 and hyphens (not at the start or end).';
  return null;
}

export function domainProblem(d: string): string | null {
  if (!d) return 'A domain is required.';
  if (d !== d.toLowerCase()) return 'Use lowercase letters.';
  if (d === 'local' || d.endsWith('.local')) return '.local is reserved for mDNS; use a DNS domain such as home.arpa.';
  if (!/^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$/.test(d)) return 'Use DNS labels separated by dots, such as home.arpa.';
  return null;
}
