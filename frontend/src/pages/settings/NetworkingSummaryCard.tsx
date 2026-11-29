import { useNavigate } from 'react-router-dom';
import { Button, Card, DescriptionList, Icon } from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useResource } from '../../hooks/useResource';
import { NETWORK_EVENTS } from '../../services/events';
import { HealthIndicator } from '../networking/health';

/** Settings → Networking at a glance, linking to the full page. */
export function NetworkingSummaryCard() {
  const navigate = useNavigate();
  const status = useResource(() => api.network.status(), [], { stream: null, refreshOn: NETWORK_EVENTS });
  const s = status.data;
  return (
    <Card title="Networking" subtitle="Server identity, local DNS, mDNS, service discovery and reverse proxy"
      headerActions={<Button icon={<Icon name="connected" />} onClick={() => navigate('/settings/networking')}>Open networking</Button>}>
      <DescriptionList columns={3} items={[
        { term: 'Server', description: s ? <span className="sy-mono">{s.identity.fqdn}</span> : '–', hint: s?.identity.mdnsHostname },
        { term: 'LAN address', description: s?.identity.primaryAddress ?? (s ? 'Unknown' : '–') },
        { term: 'Local DNS', description: s ? <HealthIndicator status={s.components.dns} label={s.dnsProviderName} /> : '–' },
        { term: 'mDNS', description: s ? <HealthIndicator status={s.components.mdns} /> : '–' },
        { term: 'Service discovery', description: s ? `${s.discoveredServers} server(s) online` : '–' },
        { term: 'Reverse proxy', description: s ? <HealthIndicator status={s.components.proxy} label={`${s.proxyProvider} · ${s.proxyRoutes} route(s)`} /> : '–' },
      ]} />
    </Card>
  );
}
