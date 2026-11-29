import { useEffect, useRef } from 'react';
import { useNavigate } from 'react-router-dom';
import { Button, Icon, Text } from '@enterprise-ui/react';
import { useDeployments } from '../../hooks/useDeployments';
import type { ApplicationDetail, Deployment } from '../../services/types';
import { duration, humanize, relativeTime, shortSha } from '../../services/format';
import { deploymentTone, isActive } from '../../components/DeploymentStatus';
import { DeploymentTimeline } from '../../components/DeploymentTimeline';

const RAIL_LENGTH = 16;

/**
 * The application's lifecycle at a glance, shown above the tabs on every
 * view: its recent deployments in order (oldest left, newest right), which
 * one is live, what failed, and what is on its way. A deployment in progress
 * also shows its pipeline, so you can watch it without leaving the page.
 */
export function LifecycleRail({ detail }: { detail: ApplicationDetail }) {
  const navigate = useNavigate();
  const a = detail.summary;
  const { data, loading } = useDeployments(a.id, RAIL_LENGTH);
  const railRef = useRef<HTMLOListElement>(null);
  const deployments = [...(data ?? [])].reverse();
  const currentId = a.currentDeployment?.id;
  const inFlight = (data ?? []).find((d) => isActive(d.status) && d.id !== currentId) ?? null;
  const newestId = data?.[0]?.id;

  // Keep the newest end of the rail in view.
  useEffect(() => {
    const el = railRef.current;
    if (el) el.scrollLeft = el.scrollWidth;
  }, [newestId, data?.length]);

  const recent = data ?? [];
  const failures = recent.filter((d) => d.status === 'FAILED').length;
  const total = a.latestDeployment?.number ?? 0;
  const open = (d: Deployment) => navigate(`/applications/${a.id}/deployments/${d.id}`);

  return (
    <section className="sy-lifecycle" aria-labelledby="sy-lifecycle-title">
      <header className="sy-lifecycle-head">
        <div className="sy-row">
          <h2 id="sy-lifecycle-title" className="sy-lifecycle-title">Lifecycle</h2>
          {total > 0 && (
            <Text tone="secondary" size="sm">
              {total} {total === 1 ? 'deployment' : 'deployments'}
              {recent.length > 0 && ` · last ${relativeTime(recent[0].createdAt)}`}
              {failures > 0 && ` · ${failures} failed of the last ${recent.length}`}
            </Text>
          )}
        </div>
        <Button size="sm" variant="tertiary" icon={<Icon name="history" />} onClick={() => navigate(`/applications/${a.id}/deployments`)}>
          Full history
        </Button>
      </header>

      {!loading && deployments.length === 0 ? (
        <Text tone="secondary" size="sm">No deployments yet. Deploy to start this application’s history.</Text>
      ) : (
        <ol ref={railRef} className="sy-rail" aria-label="Recent deployments, oldest first">
          {deployments.map((d) => {
            const live = d.id === currentId;
            const active = isActive(d.status);
            const state = live ? 'live' : active ? 'active' : deploymentTone(d.status);
            const label = live ? 'Live' : d.status === 'HEALTH_CHECK' ? 'Health check' : humanize(d.status);
            return (
              <li key={d.id} className="sy-rail-item" data-state={state}>
                <button
                  type="button"
                  className="sy-rail-node"
                  onClick={() => open(d)}
                  aria-current={live ? 'true' : undefined}
                  aria-label={`Deployment ${d.number}, ${label}, commit ${shortSha(d.commitSha)}, ${humanize(d.source)}, ${relativeTime(d.createdAt)}`}
                  title={[d.commitMessage, d.error].filter(Boolean).join('\n') || undefined}
                >
                  <span className="sy-rail-dot" aria-hidden="true" />
                  <span className="sy-rail-number">#{d.number}</span>
                  <span className="sy-rail-status">{label}</span>
                  <code className="sy-rail-sha">{shortSha(d.commitSha)}</code>
                  <span className="sy-rail-time">
                    {active ? duration(d.startedAt ?? d.createdAt, null) : relativeTime(d.createdAt)}
                  </span>
                </button>
              </li>
            );
          })}
        </ol>
      )}

      {inFlight && (
        <div className="sy-lifecycle-flight">
          <div className="sy-row">
            <strong>Deployment #{inFlight.number} in progress</strong>
            <Text tone="secondary" size="sm">
              {shortSha(inFlight.commitSha)} {inFlight.commitMessage ?? ''} · {humanize(inFlight.source)}
            </Text>
            <Button size="sm" variant="tertiary" onClick={() => open(inFlight)}>Follow build log</Button>
          </div>
          <DeploymentTimeline deployment={inFlight} />
        </div>
      )}
    </section>
  );
}
