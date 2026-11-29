import { useState } from 'react';
import { Button, DescriptionList, Dialog, FormGroup, Icon, Input, MessageStrip, StatusIndicator, Switch, Text } from '@enterprise-ui/react';
import { api, errorMessage } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import { useResource, type Resource } from '../../hooks/useResource';
import type { SettingsView } from '../../services/types';
import { lineDiff } from '../../services/lineDiff';
import { SettingsSection, useSettingsForm } from './settingsForm';

const KEYS = ['platformDomain', 'baseDomain', 'acmeEmail', 'mdns'] as const;

/**
 * Caddy routing: the platform's own hostname, a wildcard base domain for
 * applications, ACME registration and mDNS. Saving shows the Caddyfile
 * change first, because a wrong hostname can make Shipyard unreachable.
 */
export function NetworkingSection({ settings }: { settings: Resource<SettingsView> }) {
  const f = useSettingsForm(settings, KEYS);
  const { busy, run } = useAsyncAction();
  const info = useResource(() => api.platform.info(), [settings.data?.values.platformDomain, settings.data?.values.baseDomain]);
  const [preview, setPreview] = useState<{ current: string; proposed: string } | null>(null);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const [showConfig, setShowConfig] = useState<string | null>(null);
  const d = f.draft;
  const env = f.view?.environment;

  const review = async () => {
    if (!d) return;
    setPreviewError(null);
    try {
      setPreview(await api.settings.caddyPreview(Object.fromEntries(f.dirty.map((k) => [k, d[k]]))));
    } catch (e) {
      setPreviewError(errorMessage(e));
    }
  };
  const apply = async () => {
    if (await f.save()) setPreview(null);
  };
  const platformDomainChanged = f.dirty.includes('platformDomain');
  const diff = preview ? lineDiff(preview.current, preview.proposed) : [];
  const added = diff.filter((l) => l.kind === 'added').length;
  const removed = diff.filter((l) => l.kind === 'removed').length;

  return (
    <>
      <SettingsSection title="Networking" form={f} onSave={review}
        description="How Caddy routes traffic to Shipyard and to your applications. You review the generated Caddyfile before it is applied.">
        {d && env && (
          <div className="sy-stack">
            {previewError && <MessageStrip tone="error" title="Not saved">{previewError}</MessageStrip>}
            <FormGroup title="Hostnames" columns={2}>
              <Input label={f.label('platformDomain', 'Platform domain')} value={d.platformDomain} placeholder="shipyard.example.com"
                onChange={(e) => f.set('platformDomain', e.target.value)}
                description={f.hint('platformDomain', 'Where Caddy serves this Shipyard UI. Leave empty to reach Shipyard only by its port.')} />
              <Input label={f.label('baseDomain', 'Base domain')} value={d.baseDomain} placeholder="apps.example.com"
                onChange={(e) => f.set('baseDomain', e.target.value)}
                description={f.hint('baseDomain', <>Every application is also served at <code className="sy-mono">{'{name}.'}{d.baseDomain || 'base-domain'}</code>. Point a wildcard DNS record at this host.</>)} />
            </FormGroup>
            <FormGroup title="Certificates and discovery" columns={2}>
              <Input label={f.label('acmeEmail', 'ACME email')} type="email" value={d.acmeEmail} placeholder="ops@example.com" disabled={!env.https}
                onChange={(e) => f.set('acmeEmail', e.target.value)}
                description={env.https
                  ? f.hint('acmeEmail', "Let's Encrypt sends certificate expiry warnings here.")
                  : <>Used only with HTTPS, which is off. <span className="sy-default">Set <code className="sy-mono">SHIPYARD_HTTPS=true</code> and restart to enable it.</span></>} />
              <Switch label={f.label('mdns', 'Publish .local hostnames (mDNS)')} checked={d.mdns} onChange={(v) => f.set('mdns', v)}
                description={f.hint('mdns', <>Announce running applications' <code className="sy-mono">.local</code> hostnames on the local network.</>)} />
            </FormGroup>
          </div>
        )}
      </SettingsSection>

      <SettingsSection title="Caddy" description="The reverse proxy in front of Shipyard and every application. Its configuration is generated from your applications, domains and the settings above.">
        <div className="sy-stack">
          <DescriptionList columns={2} items={[
            { term: 'Status', description: info.data
              ? <StatusIndicator size="sm" tone={info.data.caddyStatus.startsWith('Applied') ? 'success' : 'warning'}>{info.data.caddyStatus}</StatusIndicator>
              : '–' },
            { term: 'HTTPS', description: env ? (env.https ? 'On · certificates from ACME' : 'Off · plain HTTP only') : '–' },
            { term: 'Admin API', description: env?.caddyAdminUrl ? <code className="sy-mono">{env.caddyAdminUrl}</code> : 'Not configured (Caddyfile written only)' },
            { term: 'Shipyard upstream', description: env ? <code className="sy-mono">{env.platformUpstream}</code> : '–' },
          ]} />
          <span className="sy-row">
            <Button icon={<Icon name="show" />} loading={busy === 'view'}
              onClick={() => run('view', () => api.platform.caddy()).then((r) => r && setShowConfig(r.config))}>View Caddyfile</Button>
            <Button icon={<Icon name="refresh" />} loading={busy === 'reload'}
              onClick={() => run('reload', () => api.platform.reloadCaddy(), (r) => r.message).then(() => info.reload())}>Reload Caddy</Button>
          </span>
          <Text tone="secondary" size="sm">
            HTTPS and the Caddy admin address are set with <code className="sy-mono">SHIPYARD_HTTPS</code> and <code className="sy-mono">SHIPYARD_CADDY_ADMIN_URL</code>,
            because Docker Compose uses them when it starts the containers.
          </Text>
        </div>
      </SettingsSection>

      <Dialog open={!!preview} onClose={() => setPreview(null)} size="lg" title="Review the Caddy change"
        footer={<><Button onClick={() => setPreview(null)}>Cancel</Button><Button variant="primary" loading={f.saving} onClick={apply}>Save and apply</Button></>}>
        <div className="sy-stack">
          {platformDomainChanged && (
            <MessageStrip tone="warning" title="Shipyard's own address changes">
              After this is applied Shipyard is served at {d?.platformDomain ? <strong>{d.platformDomain}</strong> : 'no hostname (only its port)'}.
              Make sure its DNS points at this host before you continue, or you may lose access through the old address.
            </MessageStrip>
          )}
          <Text tone="secondary" size="sm">
            {added + removed === 0
              ? 'The Caddyfile does not change (no application uses these settings yet).'
              : `In the generated Caddyfile: ${added} ${added === 1 ? 'line' : 'lines'} added, ${removed} removed.`}
          </Text>
          <pre className="sy-diff" aria-label="Caddyfile changes">
            {diff.map((l, k) => l.kind === 'skip'
              ? <span key={k} className="sy-diff-skip">… {l.count} unchanged {l.count === 1 ? 'line' : 'lines'}</span>
              : <span key={k} className="sy-diff-line" data-kind={l.kind}><span aria-hidden="true">{l.kind === 'added' ? '+' : l.kind === 'removed' ? '−' : ' '}</span>{l.text || ' '}</span>)}
          </pre>
        </div>
      </Dialog>

      <Dialog open={showConfig != null} onClose={() => setShowConfig(null)} size="lg" title="Generated Caddyfile"
        footer={<Button onClick={() => setShowConfig(null)}>Close</Button>}>
        <pre className="sy-code-block">{showConfig}</pre>
      </Dialog>
    </>
  );
}
