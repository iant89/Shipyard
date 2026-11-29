import { FormGroup, NumberInput, Select, Switch } from '@enterprise-ui/react';
import type { Resource } from '../../hooks/useResource';
import type { SettingsView } from '../../services/types';
import { SettingsSection, useSettingsForm } from './settingsForm';

const DEFAULT_KEYS = [
  'defaultAutoDeploy', 'defaultAutoUpdate', 'defaultDeployOnCreate', 'defaultAutoRollback', 'defaultCancelStaleBuilds',
  'defaultHealthCheckType', 'defaultHealthCheckTimeoutSeconds', 'defaultRestartPolicy', 'defaultCpuLimit', 'defaultMemoryLimitMb',
] as const;

const HEALTH_CHECKS = [
  { value: 'HTTP', label: 'HTTP request' },
  { value: 'TCP', label: 'TCP connection' },
  { value: 'PROCESS', label: 'Process stays up' },
  { value: 'NONE', label: 'None' },
] as const;

const RESTART_POLICIES = [
  { value: 'unless-stopped', label: 'Unless stopped' },
  { value: 'always', label: 'Always' },
  { value: 'on-failure', label: 'On failure' },
  { value: 'no', label: 'Never' },
] as const;

const cores = (v: unknown) => `${v} ${v === 1 ? 'core' : 'cores'}`;
const mb = (v: unknown) => `${v} MB`;

/** What a new application starts with; each can still be changed per application. */
export function ApplicationDefaultsSection({ settings }: { settings: Resource<SettingsView> }) {
  const f = useSettingsForm(settings, DEFAULT_KEYS);
  const d = f.draft;
  const max = f.view?.values;
  return (
    <SettingsSection title="Application defaults" form={f}
      description="What a new application starts with. Every application can still change these in its own settings; existing applications are not affected.">
      {d && (
        <div className="sy-stack">
          <FormGroup title="Automation" columns={2}>
            <Switch label={f.label('defaultAutoDeploy', 'Deploy on push')} checked={d.defaultAutoDeploy} onChange={(v) => f.set('defaultAutoDeploy', v)}
              description={f.hint('defaultAutoDeploy', 'Deploy when the GitHub webhook reports a push to the branch.')} />
            <Switch label={f.label('defaultAutoUpdate', 'Automatic updates')} checked={d.defaultAutoUpdate} onChange={(v) => f.set('defaultAutoUpdate', v)}
              description={f.hint('defaultAutoUpdate', 'Poll the branch every 90 seconds and deploy new commits, for repositories without a webhook.')} />
            <Switch label={f.label('defaultDeployOnCreate', 'Deploy when created')} checked={d.defaultDeployOnCreate} onChange={(v) => f.set('defaultDeployOnCreate', v)}
              description={f.hint('defaultDeployOnCreate', 'Start the first deployment as soon as the application is added.')} />
            <Switch label={f.label('defaultAutoRollback', 'Automatic rollback')} checked={d.defaultAutoRollback} onChange={(v) => f.set('defaultAutoRollback', v)}
              description={f.hint('defaultAutoRollback', 'Keep the previous deployment serving when a new one fails its health check.')} />
            <Switch label={f.label('defaultCancelStaleBuilds', 'Cancel stale builds')} checked={d.defaultCancelStaleBuilds} onChange={(v) => f.set('defaultCancelStaleBuilds', v)}
              description={f.hint('defaultCancelStaleBuilds', 'A newer push cancels a queued deployment of an older commit.')} />
          </FormGroup>
          <FormGroup title="Runtime" columns={2}>
            <Select label={f.label('defaultHealthCheckType', 'Health check')} value={d.defaultHealthCheckType} options={[...HEALTH_CHECKS]}
              onChange={(v) => v && f.set('defaultHealthCheckType', v)}
              description={f.hint('defaultHealthCheckType', 'How Shipyard decides a new deployment is ready for traffic.')} />
            <NumberInput label={f.label('defaultHealthCheckTimeoutSeconds', 'Health check timeout')} unit="s" min={5} max={900} step={5}
              value={d.defaultHealthCheckTimeoutSeconds} onChange={(v) => v != null && f.set('defaultHealthCheckTimeoutSeconds', v)}
              description={f.hint('defaultHealthCheckTimeoutSeconds', 'How long a deployment may take to become healthy.', (v) => `${v} s`)} />
            <Select label={f.label('defaultRestartPolicy', 'Restart policy')} value={d.defaultRestartPolicy} options={[...RESTART_POLICIES]}
              onChange={(v) => v && f.set('defaultRestartPolicy', v)}
              description={f.hint('defaultRestartPolicy', 'When Docker restarts a container that exits.', (v) => RESTART_POLICIES.find((p) => p.value === v)?.label ?? String(v))} />
            <span aria-hidden="true" />
            <NumberInput label={f.label('defaultCpuLimit', 'CPU')} unit="cores" min={0.1} max={max?.maxCpuLimit} step={0.5} precision={1}
              value={d.defaultCpuLimit} onChange={(v) => v != null && f.set('defaultCpuLimit', v)}
              description={f.hint('defaultCpuLimit', `Up to the ${max ? cores(max.maxCpuLimit) : ''} maximum.`, cores)} />
            <NumberInput label={f.label('defaultMemoryLimitMb', 'Memory')} unit="MB" min={32} max={max?.maxMemoryLimitMb} step={128}
              value={d.defaultMemoryLimitMb} onChange={(v) => v != null && f.set('defaultMemoryLimitMb', v)}
              description={f.hint('defaultMemoryLimitMb', `Up to the ${max ? mb(max.maxMemoryLimitMb) : ''} maximum.`, mb)} />
          </FormGroup>
        </div>
      )}
    </SettingsSection>
  );
}

const DEPLOYMENT_KEYS = ['concurrentDeployments', 'retainDeployments', 'crashRestartThreshold', 'allowLocalRepositories', 'maxCpuLimit', 'maxMemoryLimitMb'] as const;

/** How the platform runs deployments and how much any one application may use. */
export function DeploymentsSection({ settings }: { settings: Resource<SettingsView> }) {
  const f = useSettingsForm(settings, DEPLOYMENT_KEYS);
  const d = f.draft;
  return (
    <SettingsSection title="Deployments & limits" form={f}
      description="How many deployments run at once, what is kept for rollback, and how much any one application may use. Changes apply immediately.">
      {d && (
        <div className="sy-stack">
          <FormGroup title="Deployments" columns={2}>
            <NumberInput label={f.label('concurrentDeployments', 'Concurrent deployments')} min={1} max={32}
              value={d.concurrentDeployments} onChange={(v) => v != null && f.set('concurrentDeployments', v)}
              description={f.hint('concurrentDeployments', 'Applications that may build at the same time. Builds are CPU- and memory-heavy; others wait in the queue.')} />
            <NumberInput label={f.label('retainDeployments', 'Deployments to keep')} min={1} max={500}
              value={d.retainDeployments} onChange={(v) => v != null && f.set('retainDeployments', v)}
              description={f.hint('retainDeployments', 'Per application, the newest deployments keep their image or files so you can roll back to them. Older ones are cleaned up nightly.')} />
            <NumberInput label={f.label('crashRestartThreshold', 'Crash threshold')} unit="restarts" min={1} max={100}
              value={d.crashRestartThreshold} onChange={(v) => v != null && f.set('crashRestartThreshold', v)}
              description={f.hint('crashRestartThreshold', 'Restarts within 10 minutes after which an application is marked crashed.')} />
            <Switch label={f.label('allowLocalRepositories', 'Allow local repositories')} checked={d.allowLocalRepositories}
              onChange={(v) => f.set('allowLocalRepositories', v)}
              description={f.hint('allowLocalRepositories', <>Accept <code className="sy-mono">file://</code> repository URLs. Anyone who can add applications can then read Git repositories on the host.</>)} />
          </FormGroup>
          <FormGroup title="Limits for every application" columns={2}
            description="Applications cannot be given more than this. Applications already above a new maximum keep their limit until it is changed.">
            <NumberInput label={f.label('maxCpuLimit', 'Maximum CPU')} unit="cores" min={0.5} max={64} step={0.5} precision={1}
              value={d.maxCpuLimit} onChange={(v) => v != null && f.set('maxCpuLimit', v)}
              description={f.hint('maxCpuLimit', 'Per application container.', cores)} />
            <NumberInput label={f.label('maxMemoryLimitMb', 'Maximum memory')} unit="MB" min={64} max={262144} step={256}
              value={d.maxMemoryLimitMb} onChange={(v) => v != null && f.set('maxMemoryLimitMb', v)}
              description={f.hint('maxMemoryLimitMb', 'Per application container.', mb)} />
          </FormGroup>
        </div>
      )}
    </SettingsSection>
  );
}
