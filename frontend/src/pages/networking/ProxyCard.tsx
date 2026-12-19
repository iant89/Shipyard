import { useState } from 'react';
import { Button, Card, DescriptionList, Dialog, Form, Icon, Input, MessageStrip, Table, type TableColumn } from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import type { ProxyRouteView, ProxyView } from '../../services/types';
import { InternalLink } from '../../components/InternalLink';
import { HealthIndicator, StateIndicator } from './health';

/** Reverse-proxy routes for application hostnames. */
export function ProxyCard({ proxy, onChange }: { proxy: ProxyView; onChange: () => void }) {
  const { busy, run } = useAsyncAction();
  const [editing, setEditing] = useState<ProxyRouteView | null>(null);
  const [port, setPort] = useState('');
  const parsedPort = Number(port);
  const invalidPort = !/^\d+$/.test(port) || !Number.isInteger(parsedPort) || parsedPort < 1 || parsedPort > 65535;

  const editPort = (route: ProxyRouteView) => {
    setEditing(route);
    setPort(String(route.upstreamPort ?? ''));
  };

  const savePort = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!editing || invalidPort) return;
    const result = await run('route-port', () => api.network.updateProxyRoutePort(editing.id, parsedPort),
      `Upstream port updated to ${parsedPort}`);
    if (result) {
      setEditing(null);
      setPort('');
      onChange();
    }
  };

  const columns: TableColumn<ProxyRouteView>[] = [
    { id: 'host', header: 'Hostname', rowHeader: true, cell: (r) => <span className="sy-mono">{r.hostname}</span> },
    { id: 'upstream', header: 'Upstream', cell: (r) => <span className="sy-mono">{r.upstream ?? 'static site'}</span> },
    { id: 'app', header: 'Application', cell: (r) => <InternalLink to={`/applications/${r.applicationId}/domains`}>{r.application ?? r.applicationId}</InternalLink> },
    { id: 'tls', header: 'TLS', cell: (r) => (r.tlsEnabled ? 'Enabled' : 'HTTP') },
    { id: 'status', header: 'Status', cell: (r) => <span title={r.detail ?? undefined}><StateIndicator state={r.status} /></span> },
    { id: 'actions', header: 'Actions', align: 'end', cell: (r) => r.protocol === 'http' && r.enabled && r.upstream != null
      ? <Button size="sm" variant="tertiary" onClick={() => editPort(r)}>Edit port</Button>
      : '–' },
  ];

  return (
    <>
      <Card title="Reverse proxy" subtitle="Hostname → application routing" headerActions={<HealthIndicator status={proxy.status} />}>
        <div className="sy-stack">
          <DescriptionList columns={3} items={[
            { term: 'Proxy', description: proxy.provider + (proxy.managed ? '' : ' (admin API not configured)') },
            { term: 'Status', description: proxy.status.message },
            { term: 'Management hostname', description: proxy.platformHostnames.length ? <span className="sy-mono">{proxy.platformHostnames.join(', ')}</span> : 'Off' },
          ]} />
          {!proxy.managed && <MessageStrip tone="warning" title="Proxy reload is not configured">
            Route edits are saved to Caddy's configuration, but Shipyard cannot reload the running proxy without its admin API. Changes take effect when Caddy next loads the file.
          </MessageStrip>}
          <Table caption="Proxy routes" columns={columns} data={proxy.routes} getRowId={(r) => r.id} density="compact" responsive="stack"
            emptyState="No routes yet. Each deployed application gets one for its LAN hostname." />
          <div>
            <Button icon={<Icon name="synchronize" />} loading={busy === 'proxy'}
              onClick={() => run('proxy', () => api.network.reconcileProxy(), 'Proxy routes reconciled').then(onChange)}>Reconcile routes</Button>
          </div>
        </div>
      </Card>

      <Dialog open={!!editing} onClose={() => setEditing(null)} title={`Edit upstream port${editing ? ` · ${editing.hostname}` : ''}`} size="sm"
        footer={<>
          <Button onClick={() => setEditing(null)}>Cancel</Button>
          <Button variant="primary" type="submit" form="proxy-port-form" loading={busy === 'route-port'} disabled={invalidPort}>Save port</Button>
        </>}>
        <Form id="proxy-port-form" onSubmit={savePort} aria-label="Edit reverse-proxy upstream port">
          <div className="sy-stack">
            <MessageStrip tone={proxy.managed ? 'information' : 'warning'}
              title={proxy.managed ? 'Takes effect at the proxy immediately' : 'Saved, but the running proxy cannot be reloaded'}>
              {proxy.managed
                ? 'Shipyard will also save this as the application runtime internal port for future deployments. The current container is not restarted, so it must already be listening on this port.'
                : 'Shipyard saves this route and the application runtime internal port for future deployments. The running Caddy proxy cannot be reloaded until its admin API is configured; this change takes effect when Caddy next loads the file. The current container is not restarted.'}
            </MessageStrip>
            <Input label="Application internal port" type="number" min={1} max={65535} step={1} required autoFocus
              value={port} onChange={(e) => setPort(e.target.value)} error={port && invalidPort ? 'Enter a port from 1 to 65535.' : undefined}
              description={editing?.upstream ? `Current upstream: ${editing.upstream}` : undefined} />
          </div>
        </Form>
      </Dialog>
    </>
  );
}
