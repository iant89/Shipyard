import { MetricCard } from '@enterprise-ui/react';
import { useNavigate } from 'react-router-dom';
import { api } from '../../services/api';
import { useResource } from '../../hooks/useResource';
import type { ApplicationDetail } from '../../services/types';
import { duration, formatBytes, formatRate, relativeTime, shortSha } from '../../services/format';
import { isActive } from '../../components/DeploymentStatus';

/**
 * The application's vital signs, always visible in the page header: live
 * CPU, memory and network with a short trend, plus the deployment that is
 * serving traffic right now. Clicking a tile drills into its tab.
 */
export function VitalSigns({ detail }: { detail: ApplicationDetail }) {
  const navigate = useNavigate();
  const a = detail.summary;
  const current = a.currentDeployment;
  const latest = a.latestDeployment;
  const isStatic = (current ?? latest)?.projectType === 'STATIC' || a.projectType === 'STATIC';
  const metrics = useResource(() => api.applications.metrics(a.id), [a.id], { stream: null, refreshOn: ['MetricsUpdated'] });
  const running = !!current && a.status !== 'STOPPED' && !isStatic;
  const m = running ? metrics.data?.latest ?? null : null;
  const history = running ? (metrics.data?.history ?? []).slice(-60) : [];
  const loading = running && metrics.loading;

  const cpuLimit = metrics.data?.cpuLimit ?? detail.service.cpuLimit;
  const memLimit = (metrics.data?.memoryLimitMb ?? detail.service.memoryLimitMb) * 1048576;
  const cpuOfLimit = m && cpuLimit ? m.cpuPercent / cpuLimit : null;
  const memPct = m && memLimit ? (m.memoryBytes / memLimit) * 100 : null;
  const idle = isStatic ? 'Static site · no container' : !current ? 'Not deployed' : a.status === 'STOPPED' ? 'Stopped' : undefined;
  const toMetrics = () => navigate(`/applications/${a.id}/metrics`);
  const deploying = latest && isActive(latest.status) && latest.id !== current?.id ? latest : null;

  return (
    <div className="sy-vitals" role="group" aria-label="Application vital signs">
      <MetricCard
        title="CPU"
        headingLevel={2}
        loading={loading}
        value={m ? m.cpuPercent.toFixed(1) : '–'}
        unit={m ? '%' : undefined}
        subtitle={idle ?? `of ${cpuLimit} ${cpuLimit === 1 ? 'core' : 'cores'}`}
        tone={toneFor(cpuOfLimit)}
        sparkline={history.length > 1 ? history.map((h) => round(h.cpuPercent)) : undefined}
        onClick={isStatic ? undefined : toMetrics}
      />
      <MetricCard
        title="Memory"
        headingLevel={2}
        loading={loading}
        {...split(m ? formatBytes(m.memoryBytes) : null)}
        subtitle={idle ?? `of ${formatBytes(memLimit)}${memPct != null ? ` · ${memPct.toFixed(0)}%` : ''}`}
        tone={toneFor(memPct)}
        sparkline={history.length > 1 ? history.map((h) => round(h.memoryBytes / 1048576)) : undefined}
        onClick={isStatic ? undefined : toMetrics}
      />
      <MetricCard
        title="Network"
        headingLevel={2}
        loading={loading}
        {...split(m ? formatRate(m.networkRxRate + m.networkTxRate) : null)}
        subtitle={idle ?? (m ? `↓ ${formatRate(m.networkRxRate)} · ↑ ${formatRate(m.networkTxRate)}` : undefined)}
        sparkline={history.length > 1 ? history.map((h) => round((h.networkRxRate + h.networkTxRate) / 1024)) : undefined}
        onClick={isStatic ? undefined : toMetrics}
      />
      <MetricCard
        title={deploying ? 'Deploying' : 'Live deployment'}
        headingLevel={2}
        value={deploying ? `#${deploying.number}` : current ? `#${current.number}` : '–'}
        tone={deploying ? 'information' : current ? 'success' : undefined}
        subtitle={deploying
          ? `${shortSha(deploying.commitSha)} · ${duration(deploying.startedAt ?? deploying.createdAt, null)} so far${current ? ` · #${current.number} serving` : ''}`
          : current
            ? `${shortSha(current.commitSha)} · live ${relativeTime(current.finishedAt ?? current.startedAt ?? current.createdAt)}`
            : 'Deploy to go live'}
        onClick={() => {
          const target = deploying ?? current;
          navigate(target ? `/applications/${a.id}/deployments/${target.id}` : `/applications/${a.id}/deployments`);
        }}
      />
    </div>
  );
}

/** "388.2 MB" → value "388.2", unit "MB", so the figure stays on one line. */
function split(formatted: string | null): { value: string; unit?: string } {
  if (!formatted) return { value: '–' };
  const i = formatted.lastIndexOf(' ');
  return i > 0 ? { value: formatted.slice(0, i), unit: formatted.slice(i + 1) } : { value: formatted };
}

function round(v: number) {
  return Math.round(v * 10) / 10;
}

function toneFor(pct: number | null): 'warning' | 'error' | undefined {
  if (pct == null) return undefined;
  if (pct >= 90) return 'error';
  if (pct >= 75) return 'warning';
  return undefined;
}
