import { useNavigate } from 'react-router-dom';
import { Button, Card, Icon, MessageStrip, Page } from '@enterprise-ui/react';
import { api } from '../services/api';
import { useResource } from '../hooks/useResource';
import { useAsyncAction } from '../hooks/useAsyncAction';
import { NETWORK_EVENTS } from '../services/events';
import { appHref } from '../app/platformMode';
import { formatDateTime } from '../services/format';
import { IdentityCard } from './networking/IdentityCard';
import { LanCard } from './networking/LanCard';
import { DnsCard } from './networking/DnsCard';
import { MdnsCard } from './networking/MdnsCard';
import { ProxyCard } from './networking/ProxyCard';
import { HealthIndicator } from './networking/health';

const COMPONENTS: { key: 'identity' | 'interfaces' | 'mdns' | 'discovery' | 'dns' | 'proxy'; label: string }[] = [
  { key: 'identity', label: 'Server identity' }, { key: 'interfaces', label: 'LAN interface' }, { key: 'dns', label: 'Local DNS' },
  { key: 'mdns', label: 'mDNS' }, { key: 'discovery', label: 'Service discovery' }, { key: 'proxy', label: 'Reverse proxy' },
];

/** Settings → Networking: server identity, LAN interface, local DNS, mDNS, service discovery and reverse proxy. */
export function NetworkingPage() {
  const navigate = useNavigate();
  const live = { stream: null, refreshOn: NETWORK_EVENTS } as const;
  const status = useResource(() => api.network.status(), [], live);
  const records = useResource(() => api.network.dnsRecords(), [], live);
  const proxy = useResource(() => api.network.proxy(), [], live);
  const { busy, run } = useAsyncAction();
  const reload = () => { status.reload(); records.reload(); proxy.reload(); };
  const s = status.data;

  return (
    <Page title="Networking" subtitle="Local DNS, mDNS and service discovery for this server and its applications" width="contained"
      breadcrumbs={[{ label: 'Settings', href: appHref('/settings'), onClick: (e) => { e.preventDefault(); navigate('/settings'); } }, { label: 'Networking' }]}
      actions={<Button icon={<Icon name="synchronize" />} loading={busy === 'all'}
        onClick={() => run('all', () => api.network.reconcile(), 'Networking reconciled').then(reload)}>Reconcile now</Button>}>
      <div className="sy-stack">
        {status.error && <MessageStrip tone="error" title="Could not load networking status">{status.error}</MessageStrip>}
        {s && (
          <>
            <Card title="Status" subtitle={s.lastReconciledAt ? `Last reconciled ${formatDateTime(s.lastReconciledAt)}` : undefined}>
              <div className="sy-net-status">
                {COMPONENTS.map((c) => (
                  <div key={c.key} className="sy-net-status-item">
                    <span className="sy-net-status-label">{c.label}</span>
                    <HealthIndicator status={s.components[c.key]} />
                    <span className="sy-net-status-message">{s.components[c.key].message}</span>
                  </div>
                ))}
              </div>
              {s.lastReconcileErrors.length > 0 && (
                <MessageStrip tone="warning" title="Some steps failed; Shipyard keeps working and retries automatically">
                  {s.lastReconcileErrors.join('; ')}
                </MessageStrip>
              )}
            </Card>
            <IdentityCard status={s} onChange={reload} />
            <LanCard status={s} onChange={reload} />
            <DnsCard status={s} records={records.data ?? []} onChange={reload} />
            <MdnsCard status={s} onChange={reload} />
            {proxy.data && <ProxyCard proxy={proxy.data} onChange={reload} />}
          </>
        )}
      </div>
    </Page>
  );
}
