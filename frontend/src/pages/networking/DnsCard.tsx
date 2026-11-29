import { useEffect, useMemo, useState } from 'react';
import { Badge, Button, Card, CopyButton, DescriptionList, Form, FormGroup, Icon, Input, MessageStrip, PasswordInput, Select, Switch, Table,
  type TableColumn } from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import type { DnsProviderName, DnsRecordView, NetworkStatus } from '../../services/types';
import { InternalLink } from '../../components/InternalLink';
import { HealthIndicator, StateIndicator, domainProblem } from './health';

const PROVIDERS = [
  { value: 'manual', label: 'Manual (I add the records myself)' },
  { value: 'pihole', label: 'Pi-hole' },
  { value: 'dnsmasq', label: 'dnsmasq (hosts file)' },
];

/** Local DNS: provider, domain, automatic records and the record table. */
export function DnsCard({ status, records, onChange }: { status: NetworkStatus; records: DnsRecordView[]; onChange: () => void }) {
  const s = status.settings;
  const { busy, run } = useAsyncAction();
  const [provider, setProvider] = useState<DnsProviderName>(s.dnsProvider);
  const [domain, setDomain] = useState(s.dnsDomain);
  const [url, setUrl] = useState(s.piholeUrl ?? '');
  const [password, setPassword] = useState('');
  const [hostsFile, setHostsFile] = useState(s.dnsmasqHostsFile);
  const [test, setTest] = useState<{ ok: boolean; message: string } | null>(null);
  useEffect(() => {
    setProvider(s.dnsProvider); setDomain(s.dnsDomain); setUrl(s.piholeUrl ?? ''); setHostsFile(s.dnsmasqHostsFile);
  }, [s.dnsProvider, s.dnsDomain, s.piholeUrl, s.dnsmasqHostsFile]);
  const problem = domainProblem(domain.trim());
  const fqdnPreview = `${status.identity.hostname}.${domain.trim() || s.dnsDomain}`;

  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    if (problem) return;
    const r = await run('dns', () => api.network.updateSettings({
      dnsProvider: provider, dnsDomain: domain.trim(), piholeUrl: url.trim(), dnsmasqHostsFile: hostsFile.trim(),
      ...(password ? { piholePassword: password } : {}),
    }), 'DNS settings saved');
    if (r) { setPassword(''); setTest(null); onChange(); }
  };
  const toggle = (patch: Parameters<typeof api.network.updateSettings>[0], label: string) =>
    run('toggle', () => api.network.updateSettings(patch), label).then(onChange);

  const hostsBlock = useMemo(() => records.filter((r) => r.managed && r.value).map((r) => `${r.value} ${r.hostname}`).join('\n'), [records]);
  const columns: TableColumn<DnsRecordView>[] = [
    { id: 'host', header: 'Hostname', rowHeader: true, cell: (r) => <span className="sy-mono">{r.hostname}</span> },
    { id: 'type', header: 'Type', cell: (r) => r.type },
    { id: 'value', header: 'Address', cell: (r) => <span className="sy-mono">{r.value || '–'}</span> },
    { id: 'app', header: 'Application', cell: (r) => r.applicationId
      ? <InternalLink to={`/applications/${r.applicationId}/domains`}>{r.application ?? r.applicationId}</InternalLink> : r.managed ? 'Server' : '–' },
    { id: 'status', header: 'Status', cell: (r) => <span title={r.detail ?? undefined}><StateIndicator state={r.status} /></span> },
    { id: 'managed', header: 'Managed', cell: (r) => r.managed ? 'Yes' : <Badge>No — never changed by Shipyard</Badge> },
  ];

  return (
    <Card title="Local DNS" subtitle="DNS records for this server and its applications"
      headerActions={<HealthIndicator status={status.components.dns} />}>
      <div className="sy-stack">
        <DescriptionList columns={4} items={[
          { term: 'Provider', description: status.dnsProviderName },
          { term: 'Domain', description: <span className="sy-mono">{s.dnsDomain}</span> },
          { term: 'Status', description: status.components.dns.message },
          { term: 'Managed records', description: String(status.managedRecords) },
        ]} />
        {!status.dnsAuthoritative && s.automaticDns && (
          <MessageStrip tone="information" title="Manual mode">
            Shipyard does not write to a DNS server. Add these records to your router or DNS server (or one wildcard record
            {' '}<code className="sy-mono">*.{status.identity.fqdn}</code> → <code className="sy-mono">{status.identity.primaryAddress ?? 'this server'}</code>),
            or choose Pi-hole or dnsmasq to have Shipyard manage them.
            {hostsBlock && <div className="sy-row" style={{ marginTop: 'var(--eui-space-2)' }}><CopyButton value={hostsBlock} size="sm" label="Copy as hosts file" /> Copy as hosts file</div>}
          </MessageStrip>
        )}
        <Form onSubmit={save} aria-label="DNS provider">
          <FormGroup columns={2}>
            <Select label="DNS provider" value={provider} options={PROVIDERS} onChange={(v) => v && setProvider(v as DnsProviderName)} />
            <Input label="Local DNS domain" value={domain} onChange={(e) => setDomain(e.target.value)} required error={problem ?? undefined}
              description={problem ? undefined : `Server FQDN: ${fqdnPreview}. home.arpa is reserved for home networks (RFC 8375); .local belongs to mDNS.`} />
            {provider === 'pihole' && <>
              <Input label="Pi-hole URL" value={url} onChange={(e) => setUrl(e.target.value)} placeholder="http://pi.hole" required
                description="Pi-hole v6 and v5 are supported." />
              <PasswordInput label="Password or app password" purpose="current" autoComplete="off" value={password} onChange={(e) => setPassword(e.target.value)}
                description={s.piholePasswordSet ? 'Saved (encrypted). Enter a new one to replace it.' : 'For Pi-hole v5, the API token. Stored encrypted, never shown again.'} />
            </>}
            {provider === 'dnsmasq' && (
              <Input label="Hosts file" value={hostsFile} onChange={(e) => setHostsFile(e.target.value)} required
                description="Point dnsmasq at it with hostsdir= (reloads automatically) or addn-hosts=. Lines outside Shipyard's block are kept." />
            )}
          </FormGroup>
          <div className="sy-row">
            <Button type="submit" variant="primary" loading={busy === 'dns'} disabled={!!problem}>Save</Button>
            <Button icon={<Icon name="connected" />} loading={busy === 'test'}
              onClick={() => run('test', () => api.network.testDns(), (r) => r.message).then((r) => r && setTest(r))}>Test connection</Button>
            <Button icon={<Icon name="refresh" />} loading={busy === 'reconcile'}
              onClick={() => run('reconcile', () => api.network.reconcileDns(),
                (r) => `Records reconciled: ${r.created} created, ${r.updated} updated, ${r.deleted} deleted`).then(onChange)}>Refresh records</Button>
          </div>
        </Form>
        {test && <MessageStrip tone={test.ok ? 'success' : 'error'} announce="polite">{test.message}</MessageStrip>}
        <FormGroup columns={2}>
          <Switch label="Automatic DNS" checked={s.automaticDns} description="Create, update and remove Shipyard's records automatically."
            onChange={(v) => toggle({ automaticDns: v }, `Automatic DNS ${v ? 'on' : 'off'}`)} />
          <Switch label="Application hostnames" checked={s.applicationHostnames}
            description={`Every application gets <name>.${status.identity.fqdn}.`}
            onChange={(v) => toggle({ applicationHostnames: v }, `Application hostnames ${v ? 'on' : 'off'}`)} />
          <Switch label="Management hostname" checked={s.managementHostname}
            description={`Serve Shipyard itself at shipyard.${status.identity.fqdn}.`}
            onChange={(v) => toggle({ managementHostname: v }, `Management hostname ${v ? 'on' : 'off'}`)} />
        </FormGroup>
        <Table caption="DNS records" columns={columns} data={records} getRowId={(r) => r.id} density="compact" responsive="stack"
          emptyState="No records yet. They are created when the LAN address is known and applications are deployed." />
      </div>
    </Card>
  );
}
