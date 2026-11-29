import { useEffect, useState } from 'react';
import { Button, Card, DescriptionList, Dialog, Form, Icon, Input, Link, MessageStrip, Switch } from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import { useResource } from '../../hooks/useResource';
import type { ApplicationDetail, ApplicationNetwork } from '../../services/types';
import { StateIndicator } from '../networking/health';
import { InternalLink } from '../../components/InternalLink';
import { ApplicationStatus } from '../../components/ApplicationStatus';

const LIVE = ['network.status.changed', 'network.dns.record.created', 'network.dns.record.updated', 'network.dns.record.deleted',
  'network.proxy.route.created', 'network.proxy.route.updated', 'network.proxy.route.removed', 'DeploymentHealthy', 'DeploymentRolledBack'];

const STATE_HELP: Record<ApplicationNetwork['state'], string> = {
  READY: 'Reachable on the local network by name',
  DEGRADED: 'The application runs, but is not fully reachable by name',
  PENDING: 'The hostname is assigned on the first deployment',
  DISABLED: 'No LAN hostname',
};

/** The application's LAN hostname (grafana.saturn.home.arpa): DNS record, proxy route, TLS. */
export function LanHostnameCard({ detail }: { detail: ApplicationDetail }) {
  const a = detail.summary;
  const net = useResource(() => api.network.application(a.id), [a.id], { stream: a.id, refreshOn: LIVE });
  const { busy, run } = useAsyncAction();
  const [editing, setEditing] = useState(false);
  const n = net.data ?? detail.network ?? null;
  if (!n) return null;

  return (
    <Card title="Local network hostname" subtitle={STATE_HELP[n.state]} headerActions={<StateIndicator state={n.state} />}>
      <div className="sy-stack">
        {n.state === 'DEGRADED' && n.detail && <MessageStrip tone="warning" title="Degraded">{n.detail}</MessageStrip>}
        <DescriptionList columns={3} items={[
          { term: 'Application', description: a.name },
          { term: 'Status', description: <ApplicationStatus status={a.status} size="sm" /> },
          { term: 'Internal address', description: <span className="sy-mono">{n.internalAddress ?? '–'}</span> },
          { term: 'LAN URL', description: n.url ? <Link href={n.url} target="_blank" rel="noreferrer">{n.url}</Link>
            : n.hostname ? <span className="sy-mono">{n.hostname}</span> : '–', hint: n.custom ? 'Custom hostname' : n.hostname ? 'Generated' : undefined },
          { term: 'DNS', description: <span title={n.dnsDetail ?? undefined}><StateIndicator state={n.dnsStatus} /></span>,
            hint: n.dnsAddress ? `→ ${n.dnsAddress}` : undefined },
          { term: 'Reverse proxy', description: <span title={n.proxyDetail ?? undefined}><StateIndicator state={n.proxyStatus} /></span> },
          { term: 'TLS', description: n.tlsEnabled ? 'Enabled' : 'HTTP (local names cannot get public certificates)' },
        ]} />
        <div className="sy-row">
          <Button variant="primary" icon={<Icon name="internet-browser" />} disabled={!n.url}
            onClick={() => n.url && window.open(n.url, '_blank', 'noopener')}>Open</Button>
          <Button icon={<Icon name="edit" />} onClick={() => setEditing(true)}>Edit hostname</Button>
          <Button icon={<Icon name="connected" />} loading={busy === 'test'} disabled={!n.hostname || !n.enabled}
            onClick={() => run('test', () => api.network.testApplication(a.id),
              (r) => r.state === 'READY' ? `${r.hostname} is reachable` : `Problems found: ${r.detail ?? r.state}`).then((r) => r && net.setData(r))}>
            Test connectivity</Button>
          <InternalLink to="/settings/networking">Networking settings</InternalLink>
        </div>
      </div>
      <EditHostnameDialog open={editing} network={n} applicationId={a.id} onClose={() => setEditing(false)}
        onSaved={(r) => { net.setData(r); setEditing(false); }} />
    </Card>
  );
}

function EditHostnameDialog({ open, network, applicationId, onClose, onSaved }: {
  open: boolean; network: ApplicationNetwork; applicationId: string; onClose: () => void; onSaved: (n: ApplicationNetwork) => void;
}) {
  const { busy, run } = useAsyncAction();
  const [hostname, setHostname] = useState(network.hostname ?? network.generatedHostname);
  const [enabled, setEnabled] = useState(network.enabled);
  const [problems, setProblems] = useState<string[]>([]);
  useEffect(() => {
    if (open) { setHostname(network.hostname ?? network.generatedHostname); setEnabled(network.enabled); setProblems([]); }
  }, [open, network.hostname, network.generatedHostname, network.enabled]);

  // Check availability as the user types (database, DNS provider and proxy are consulted server-side).
  useEffect(() => {
    const h = hostname.trim();
    if (!open || !h || h === network.hostname) { setProblems([]); return; }
    const t = setTimeout(() => {
      api.network.checkHostname(applicationId, h).then((r) => setProblems(r.problems)).catch(() => setProblems([]));
    }, 400);
    return () => clearTimeout(t);
  }, [hostname, open, applicationId, network.hostname]);

  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    const h = hostname.trim();
    const r = await run('save', () => api.network.updateApplication(applicationId, {
      hostname: h === network.generatedHostname ? '' : h, enabled,
    }), (x) => (x.enabled ? `Hostname is ${x.hostname}` : 'LAN hostname turned off'));
    if (r) onSaved(r);
  };

  return (
    <Dialog open={open} onClose={onClose} title="Edit hostname" size="sm"
      footer={<><Button onClick={onClose}>Cancel</Button>
        <Button variant="primary" type="submit" form="lan-hostname-form" loading={busy === 'save'} disabled={enabled && problems.length > 0}>Save</Button></>}>
      <Form id="lan-hostname-form" onSubmit={save} aria-label="Edit hostname">
        <Switch label="LAN hostname" checked={enabled} onChange={setEnabled}
          description="Off removes the DNS record and proxy route Shipyard created for it." />
        <Input label="Hostname" value={hostname} onChange={(e) => setHostname(e.target.value.toLowerCase())} disabled={!enabled} required={enabled}
          error={problems.length ? problems.join(' ') : undefined}
          description={problems.length ? undefined : `Generated: ${network.generatedHostname}. Any name in your DNS, such as media.home.arpa; not .local.`}
          endAdornment={hostname !== network.generatedHostname && enabled
            ? <Button size="sm" variant="tertiary" onClick={() => setHostname(network.generatedHostname)}>Use generated</Button> : undefined} />
      </Form>
    </Dialog>
  );
}
