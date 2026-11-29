import { useState } from 'react';
import { Button, Card, DescriptionList, Dialog, Icon, Link, MessageStrip, Page, StatusIndicator } from '@enterprise-ui/react';
import { api } from '../services/api';
import { useResource } from '../hooks/useResource';
import { useAsyncAction } from '../hooks/useAsyncAction';
import { formatDateTime, relativeTime } from '../services/format';
import type { DiscoveredServer } from '../services/types';
import { recordTone } from './networking/health';
import { InternalLink } from '../components/InternalLink';

const LIVE = ['network.mdns.service.added', 'network.mdns.service.removed', 'network.mdns.started', 'network.mdns.stopped', 'network.status.changed'];
const STATUS_LABEL = { ONLINE: 'Online', OFFLINE: 'Offline', UNKNOWN: 'Unknown' } as const;

/** Servers → Local servers: other Shipyard servers found with mDNS / DNS-SD. */
export function LocalServersPage() {
  const discovery = useResource(() => api.network.discovery(), [], { stream: null, refreshOn: LIVE });
  const identity = useResource(() => api.network.identity(), []);
  const { busy, run } = useAsyncAction();
  const [open, setOpen] = useState<DiscoveredServer | null>(null);
  const servers = discovery.data?.servers ?? [];
  const self = identity.data;

  return (
    <Page title="Local servers" subtitle="Shipyard servers on this network, found with mDNS (_shipyard._tcp)"
      actions={<Button icon={<Icon name="refresh" />} loading={busy === 'refresh'}
        onClick={() => run('refresh', () => api.network.refreshDiscovery()).then((r) => r && discovery.setData(r))}>Refresh</Button>}>
      <div className="sy-stack">
        {discovery.data && discovery.data.status.health !== 'HEALTHY' && (
          <MessageStrip tone={discovery.data.status.health === 'DISABLED' ? 'information' : 'warning'}>
            {discovery.data.status.message}. <InternalLink to="/settings/networking">Networking settings</InternalLink>
          </MessageStrip>
        )}
        <MessageStrip tone="information">
          Discovery is a hint, not authentication: a server listed here is never trusted or managed automatically.
        </MessageStrip>
        <div className="sy-server-cards">
          {self && (
            <Card title={`${self.hostname} (this server)`} subtitle={self.mdnsHostname}
              headerActions={<StatusIndicator tone="success">Online</StatusIndicator>}>
              <DescriptionList columns={1} layout="inline" items={[
                { term: 'Address', description: <span className="sy-mono">{self.primaryAddress ?? 'unknown'}</span> },
                { term: 'FQDN', description: <span className="sy-mono">{self.fqdn}</span> },
              ]} />
            </Card>
          )}
          {servers.map((s) => (
            <Card key={s.serverId} title={s.hostname} subtitle={s.mdnsHostname ?? undefined} onClick={() => setOpen(s)}
              headerActions={<StatusIndicator tone={recordTone(s.status)}>{STATUS_LABEL[s.status]}</StatusIndicator>}>
              <DescriptionList columns={1} layout="inline" items={[
                { term: 'Address', description: <span className="sy-mono">{s.ipAddresses.join(', ') || '–'}</span> },
                { term: 'Version', description: s.version ? `Shipyard ${s.version}` : '–' },
                { term: 'Last seen', description: relativeTime(s.lastSeen) },
              ]} />
            </Card>
          ))}
        </div>
        {discovery.data && servers.length === 0 && (
          <p style={{ color: 'var(--eui-color-text-secondary)' }}>No other Shipyard servers found on this network yet.</p>
        )}
      </div>
      <Dialog open={!!open} onClose={() => setOpen(null)} title={open?.name ?? ''} size="md"
        footer={<Button onClick={() => setOpen(null)}>Close</Button>}>
        {open && (
          <DescriptionList columns={2} items={[
            { term: 'Status', description: <StatusIndicator tone={recordTone(open.status)}>{STATUS_LABEL[open.status]}</StatusIndicator> },
            { term: 'Server ID', description: <span className="sy-mono">{open.serverId}</span> },
            { term: 'Hostname', description: <span className="sy-mono">{open.hostname}</span> },
            { term: 'mDNS name', description: <span className="sy-mono">{open.mdnsHostname ?? '–'}</span> },
            { term: 'Addresses', description: <span className="sy-mono">{open.ipAddresses.join(', ') || '–'}</span> },
            { term: 'FQDN', description: <span className="sy-mono">{open.fqdn ?? '–'}</span> },
            { term: 'Version', description: open.version ?? '–' },
            { term: 'API', description: open.api ?? '–' },
            { term: 'Services', description: open.services.map((x) => <div key={x} className="sy-mono">{x} · port {open.port}</div>) },
            { term: 'Connection', description: open.url
              ? <Link href={open.url} target="_blank" rel="noreferrer">{open.url}</Link> : '–', hint: 'Signing in to it needs its own credentials' },
            { term: 'First seen', description: formatDateTime(open.firstSeen) },
            { term: 'Last seen', description: formatDateTime(open.lastSeen) },
          ]} />
        )}
      </Dialog>
    </Page>
  );
}
