import { useEffect, useState } from 'react';
import { Button, Card, CopyButton, DescriptionList, Form, FormGroup, Input } from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import type { NetworkStatus } from '../../services/types';
import { HealthIndicator, serverHostnameProblem } from './health';

/** Server identity: hostname (configurable), mDNS name, FQDN, persistent id, LAN address. */
export function IdentityCard({ status, onChange }: { status: NetworkStatus; onChange: () => void }) {
  const id = status.identity;
  const { busy, run } = useAsyncAction();
  const [hostname, setHostname] = useState(id.configured ? id.hostname : '');
  useEffect(() => setHostname(id.configured ? id.hostname : ''), [id.configured, id.hostname]);
  const effective = hostname.trim() || id.osHostname?.toLowerCase().split('.')[0] || id.hostname;
  const problem = serverHostnameProblem(hostname.trim());

  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    if (problem) return;
    const r = await run('host', () => api.network.setHostname(hostname.trim() || null), (x) => `Hostname is now ${x.hostname}`);
    if (r) onChange();
  };

  return (
    <Card title="Server identity" subtitle="How this server is named on the local network" headerActions={<HealthIndicator status={status.components.identity} />}>
      <div className="sy-stack">
        <DescriptionList columns={2} items={[
          { term: 'Hostname', description: <span className="sy-mono">{id.hostname}</span>, hint: id.configured ? 'Set in Shipyard' : 'From the operating system' },
          { term: 'mDNS hostname', description: <span className="sy-mono">{id.mdnsHostname}</span> },
          { term: 'FQDN', description: <span className="sy-row"><span className="sy-mono">{id.fqdn}</span><CopyButton value={id.fqdn} size="sm" label="Copy FQDN" /></span> },
          { term: 'Server ID', description: <span className="sy-row"><span className="sy-mono">{id.id}</span><CopyButton value={id.id} size="sm" label="Copy server ID" /></span>,
            hint: 'Stays the same when the address or hostname changes' },
          { term: 'LAN address', description: id.primaryAddress ? <span className="sy-mono">{id.primaryAddress}</span> : 'Unknown' },
          { term: 'Interface', description: id.lanInterface ? <span className="sy-mono">{id.lanInterface}</span> : '–' },
        ]} />
        <Form onSubmit={save} aria-label="Server hostname">
          <FormGroup columns={2}>
            <Input label="Hostname" value={hostname} onChange={(e) => setHostname(e.target.value)} placeholder={id.osHostname ?? 'saturn'}
              error={problem ?? undefined}
              description={problem ? undefined : `mDNS ${effective}.local · DNS ${effective}.${id.dnsDomain}. Leave empty to use the operating system's hostname.`} />
          </FormGroup>
          <div><Button type="submit" variant="primary" loading={busy === 'host'} disabled={!!problem}>Save</Button></div>
        </Form>
      </div>
    </Card>
  );
}
