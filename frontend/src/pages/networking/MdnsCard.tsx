import { Button, Card, DescriptionList, FormGroup, Icon, Input, MessageStrip, Switch } from '@enterprise-ui/react';
import { useState } from 'react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import type { NetworkStatus } from '../../services/types';
import { InternalLink } from '../../components/InternalLink';
import { HealthIndicator } from './health';

/** mDNS advertisement (saturn.local, _shipyard._tcp) and service discovery. */
export function MdnsCard({ status, onChange }: { status: NetworkStatus; onChange: () => void }) {
  const m = status.mdns;
  const s = status.settings;
  const { busy, run } = useAsyncAction();
  const [timeout, setTimeoutValue] = useState(String(s.discoveryOfflineSeconds));
  const running = m.status.health === 'HEALTHY';

  return (
    <div className="sy-grid-2">
      <Card title="mDNS" subtitle="Advertises this server on the local network"
        headerActions={<HealthIndicator status={m.status} label={!m.enabled ? 'Disabled' : running ? 'Running' : undefined} />}>
        <div className="sy-stack">
          {m.enabled && m.status.health !== 'HEALTHY' && (
            <MessageStrip tone="warning" title="mDNS is degraded">
              {m.status.message}. On the server, check <code className="sy-mono">docker compose ps mdns</code> and{' '}
              <code className="sy-mono">docker compose logs mdns</code>.
            </MessageStrip>
          )}
          <DescriptionList columns={2} items={[
            { term: 'Hostname', description: <span className="sy-mono">{m.hostname}</span>, hint: m.hostnameDetail },
            { term: 'Interface', description: m.interfaceName ? <span className="sy-mono">{m.interfaceName}</span> : 'All LAN interfaces' },
            { term: 'Advertised services', description: m.advertisedServices.length ? m.advertisedServices.map((x) => <div key={x} className="sy-mono">{x}</div>) : 'None' },
            { term: 'Discovered servers', description: String(status.discoveredServers) },
            { term: 'Other mDNS responders on the host', description: m.otherResponders > 0 ? `${m.otherResponders} (for example Avahi; Shipyard shares port 5353)` : 'None' },
            { term: 'Provider', description: m.provider },
          ]} />
          <div className="sy-row">
            {m.enabled
              ? <Button icon={<Icon name="stop" />} loading={busy === 'stop'} onClick={() => run('stop', () => api.network.stopMdns(), 'mDNS advertisement stopped').then(onChange)}>Disable mDNS</Button>
              : <Button variant="primary" icon={<Icon name="media-play" />} loading={busy === 'start'} onClick={() => run('start', () => api.network.startMdns(), 'mDNS advertisement started').then(onChange)}>Enable mDNS</Button>}
            <Button icon={<Icon name="refresh" />} loading={busy === 'refresh'} onClick={() => run('refresh', () => api.network.reconcile(), 'mDNS refreshed').then(onChange)}>Refresh</Button>
          </div>
        </div>
      </Card>
      <Card title="Service discovery" subtitle="Other Shipyard servers on this network" headerActions={<HealthIndicator status={status.components.discovery} />}>
        <div className="sy-stack">
          <p style={{ margin: 0, color: 'var(--eui-color-text-secondary)' }}>
            {status.components.discovery.message}. Discovery only tells Shipyard a server exists: managing one still needs its credentials.
          </p>
          <FormGroup columns={1}>
            <Switch label="Discover other servers" checked={s.automaticDiscovery}
              onChange={(v) => run('disc', () => api.network.updateSettings({ automaticDiscovery: v }), `Discovery ${v ? 'on' : 'off'}`).then(onChange)} />
            <Input label="Offline after (seconds)" type="number" min={30} value={timeout} onChange={(e) => setTimeoutValue(e.target.value)}
              description="A server is only marked offline after this long without an answer, never after one missed query."
              onBlur={() => Number(timeout) !== s.discoveryOfflineSeconds && Number(timeout) >= 30
                && run('timeout', () => api.network.updateSettings({ discoveryOfflineSeconds: Number(timeout) }), 'Offline timeout saved').then(onChange)} />
          </FormGroup>
          <div className="sy-row">
            <InternalLink to="/servers">View local servers</InternalLink>
          </div>
        </div>
      </Card>
    </div>
  );
}
