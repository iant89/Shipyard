import { Button, Card, DescriptionList, Icon, Table, type TableColumn } from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import type { ProxyRouteView, ProxyView } from '../../services/types';
import { InternalLink } from '../../components/InternalLink';
import { HealthIndicator, StateIndicator } from './health';

/** Reverse-proxy routes for application hostnames. */
export function ProxyCard({ proxy, onChange }: { proxy: ProxyView; onChange: () => void }) {
  const { busy, run } = useAsyncAction();
  const columns: TableColumn<ProxyRouteView>[] = [
    { id: 'host', header: 'Hostname', rowHeader: true, cell: (r) => <span className="sy-mono">{r.hostname}</span> },
    { id: 'upstream', header: 'Upstream', cell: (r) => <span className="sy-mono">{r.upstream ?? 'static site'}</span> },
    { id: 'app', header: 'Application', cell: (r) => <InternalLink to={`/applications/${r.applicationId}/domains`}>{r.application ?? r.applicationId}</InternalLink> },
    { id: 'tls', header: 'TLS', cell: (r) => (r.tlsEnabled ? 'Enabled' : 'HTTP') },
    { id: 'status', header: 'Status', cell: (r) => <span title={r.detail ?? undefined}><StateIndicator state={r.status} /></span> },
  ];
  return (
    <Card title="Reverse proxy" subtitle="Hostname → application routing" headerActions={<HealthIndicator status={proxy.status} />}>
      <div className="sy-stack">
        <DescriptionList columns={3} items={[
          { term: 'Proxy', description: proxy.provider + (proxy.managed ? '' : ' (admin API not configured)') },
          { term: 'Status', description: proxy.status.message },
          { term: 'Management hostname', description: proxy.platformHostnames.length ? <span className="sy-mono">{proxy.platformHostnames.join(', ')}</span> : 'Off' },
        ]} />
        <Table caption="Proxy routes" columns={columns} data={proxy.routes} getRowId={(r) => r.id} density="compact" responsive="stack"
          emptyState="No routes yet. Each deployed application gets one for its LAN hostname." />
        <div>
          <Button icon={<Icon name="synchronize" />} loading={busy === 'proxy'}
            onClick={() => run('proxy', () => api.network.reconcileProxy(), 'Proxy routes reconciled').then(onChange)}>Reconcile routes</Button>
        </div>
      </div>
    </Card>
  );
}
