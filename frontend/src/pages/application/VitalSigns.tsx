import { MetricCard } from '@enterprise-ui/react';
import { useNavigate } from 'react-router-dom';
import { api } from '../../services/api';
import { useResource } from '../../hooks/useResource';
import { useDeployments } from '../../hooks/useDeployments';
import type { ApplicationDetail, ApplicationSummary, Deployment } from '../../services/types';
import { duration, formatBytes, formatRate, relativeTime, shortSha } from '../../services/format';
import { isActive } from '../../components/DeploymentStatus';

/** Static sites are files served by Caddy: no container, so no CPU, memory, logs or console. */
export function isStaticApp(a: ApplicationSummary): boolean {
  return (a.currentDeployment ?? a.latestDeployment)?.projectType === 'STATIC' || (!a.currentDeployment && !a.latestDeployment && a.projectType === 'STATIC');
}

/** How many recent deployments the build-time and success-rate tiles look at. */
const RECENT = 16;

/**
 * The application's vital signs, always visible in the page header. A
 * server shows live CPU, memory and network; a static site has no process,
 * so it shows what does matter for it: whether it is serving, how long
 * builds take and how reliably they succeed. Both end with the deployment
 * that is live (or on its way). Clicking a tile drills into its tab.
 */
export function VitalSigns({ detail }: { detail: ApplicationDetail }) {
  return (
    <div className="sy-vitals" role="group" aria-label="Application vital signs">
      {isStaticApp(detail.summary) ? <StaticTiles detail={detail} /> : <ServerTiles detail={detail} />}
      <LiveDeploymentTile detail={detail} />
    </div>
  );
}

function ServerTiles({ detail }: { detail: ApplicationDetail }) {
  const navigate = useNavigate();
  const a = detail.summary;
  const current = a.currentDeployment;
  const metrics = useResource(() => api.applications.metrics(a.id), [a.id], { stream: null, refreshOn: ['MetricsUpdated'] });
  const running = !!current && a.status !== 'STOPPED';
  const m = running ? metrics.data?.latest ?? null : null;
  const history = running ? (metrics.data?.history ?? []).slice(-60) : [];
  const loading = running && metrics.loading;

  const cpuLimit = metrics.data?.cpuLimit ?? detail.service.cpuLimit;
  const memLimit = (metrics.data?.memoryLimitMb ?? detail.service.memoryLimitMb) * 1048576;
  const cpuOfLimit = m && cpuLimit ? m.cpuPercent / cpuLimit : null;
  const memPct = m && memLimit ? (m.memoryBytes / memLimit) * 100 : null;
  const idle = !current ? 'Not deployed' : a.status === 'STOPPED' ? 'Stopped' : undefined;
  const toMetrics = () => navigate(`/applications/${a.id}/metrics`);

  return (
    <>
      <MetricCard
        title="CPU"
        headingLevel={2}
        loading={loading}
        value={m ? m.cpuPercent.toFixed(1) : '–'}
        unit={m ? '%' : undefined}
        subtitle={idle ?? `of ${cpuLimit} ${cpuLimit === 1 ? 'core' : 'cores'}`}
        tone={toneFor(cpuOfLimit)}
        sparkline={history.length > 1 ? history.map((h) => round(h.cpuPercent)) : undefined}
        onClick={toMetrics}
      />
      <MetricCard
        title="Memory"
        headingLevel={2}
        loading={loading}
        {...split(m ? formatBytes(m.memoryBytes) : null)}
        subtitle={idle ?? `of ${formatBytes(memLimit)}${memPct != null ? ` · ${memPct.toFixed(0)}%` : ''}`}
        tone={toneFor(memPct)}
        sparkline={history.length > 1 ? history.map((h) => round(h.memoryBytes / 1048576)) : undefined}
        onClick={toMetrics}
      />
      <MetricCard
        title="Network"
        headingLevel={2}
        loading={loading}
        {...split(m ? formatRate(m.networkRxRate + m.networkTxRate) : null)}
        subtitle={idle ?? (m ? `↓ ${formatRate(m.networkRxRate)} · ↑ ${formatRate(m.networkTxRate)}` : undefined)}
        sparkline={history.length > 1 ? history.map((h) => round((h.networkRxRate + h.networkTxRate) / 1024)) : undefined}
        onClick={toMetrics}
      />
    </>
  );
}

function StaticTiles({ detail }: { detail: ApplicationDetail }) {
  const navigate = useNavigate();
  const a = detail.summary;
  const { data, loading } = useDeployments(a.id, RECENT);
  const recent = data ?? [];

  const serving = !!a.currentDeployment && a.status !== 'STOPPED';
  const domains = detail.domains.length;
  const https = detail.domains.filter((d) => d.tlsEnabled).length;

  // Build time: successful builds only, oldest first for the trend line.
  const builds = recent.filter((d) => d.buildStatus === 'SUCCEEDED' && d.startedAt && d.finishedAt).reverse();
  const seconds = builds.map((d) => elapsedSeconds(d));
  const last = builds[builds.length - 1];
  const median = seconds.length ? [...seconds].sort((x, y) => x - y)[Math.floor(seconds.length / 2)] : null;
  const lastSeconds = last ? elapsedSeconds(last) : null;
  const slow = lastSeconds != null && median != null && seconds.length >= 4 && lastSeconds > median * 1.5;

  // Success rate over finished deployments; cancelled ones say nothing about reliability.
  const finished = recent.filter((d) => !isActive(d.status) && d.status !== 'CANCELLED');
  const failed = finished.filter((d) => d.status === 'FAILED').length;
  const rate = finished.length ? ((finished.length - failed) / finished.length) * 100 : null;

  return (
    <>
      <MetricCard
        title="Serving"
        headingLevel={2}
        value={!a.currentDeployment ? '–' : serving ? 'Online' : 'Offline'}
        tone={!a.currentDeployment ? undefined : serving ? 'success' : 'warning'}
        subtitle={domains
          ? `${domains} ${domains === 1 ? 'domain' : 'domains'}${https ? ` · ${https === domains ? '' : `${https} `}HTTPS` : ''} · via Caddy`
          : 'No domain · via Caddy'}
        onClick={() => navigate(`/applications/${a.id}/domains`)}
      />
      <MetricCard
        title="Build time"
        headingLevel={2}
        loading={loading}
        value={lastSeconds != null ? formatSeconds(lastSeconds) : '–'}
        subtitle={median != null && builds.length > 1 ? `Last build · median ${formatSeconds(median)} over ${builds.length}` : last ? 'Last build' : 'No successful build yet'}
        tone={slow ? 'warning' : undefined}
        sparkline={seconds.length > 1 ? seconds : undefined}
        onClick={() => navigate(`/applications/${a.id}/deployments`)}
      />
      <MetricCard
        title="Deploy success"
        headingLevel={2}
        loading={loading}
        value={rate != null ? rate.toFixed(0) : '–'}
        unit={rate != null ? '%' : undefined}
        subtitle={finished.length ? `${finished.length - failed} of the last ${finished.length} succeeded` : 'No finished deployments'}
        tone={rate == null ? undefined : rate < 50 ? 'error' : rate < 80 ? 'warning' : undefined}
        onClick={() => navigate(`/applications/${a.id}/deployments`)}
      />
    </>
  );
}

function LiveDeploymentTile({ detail }: { detail: ApplicationDetail }) {
  const navigate = useNavigate();
  const a = detail.summary;
  const current = a.currentDeployment;
  const latest = a.latestDeployment;
  const deploying = latest && isActive(latest.status) && latest.id !== current?.id ? latest : null;
  return (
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
  );
}

function elapsedSeconds(d: Deployment): number {
  return Math.max(0, Math.round((new Date(d.finishedAt!).getTime() - new Date(d.startedAt!).getTime()) / 1000));
}

function formatSeconds(s: number): string {
  if (s < 60) return `${s}s`;
  return `${Math.floor(s / 60)}m ${s % 60}s`;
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
