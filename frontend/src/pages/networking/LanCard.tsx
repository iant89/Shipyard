import { useEffect, useState } from 'react';
import { Badge, Button, Card, Form, FormGroup, Input, MessageStrip, Select, StatusIndicator, Table, type TableColumn } from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import type { NetworkInterfaceInfo, NetworkStatus } from '../../services/types';
import { HealthIndicator } from './health';

const SOURCE: Record<string, string> = {
  agent: 'Host interfaces, reported by the mDNS agent on the host network',
  local: 'Interfaces of the machine Shipyard runs on',
  container: "Only Shipyard's own container is visible (the mDNS agent is not running)",
};

/** LAN interface selection and the host's interfaces. Never assumes eth0. */
export function LanCard({ status, onChange }: { status: NetworkStatus; onChange: () => void }) {
  const snap = status.interfaces;
  const s = status.settings;
  const { busy, run } = useAsyncAction();
  const [iface, setIface] = useState(s.lanInterface ?? '');
  const [address, setAddress] = useState(s.lanAddress ?? '');
  useEffect(() => { setIface(s.lanInterface ?? ''); setAddress(s.lanAddress ?? ''); }, [s.lanInterface, s.lanAddress]);
  const addressProblem = address.trim() && !/^\d{1,3}(\.\d{1,3}){3}$/.test(address.trim()) ? 'An IPv4 address such as 10.251.2.10' : null;

  const options = [
    { value: '', label: `Automatic${snap.preferred && !s.lanInterface ? ` (${snap.preferred.name})` : ''}` },
    ...snap.interfaces.filter((i) => !i.loopback).map((i) => ({
      value: i.name, label: `${i.name} — ${i.ipv4[0] ?? 'no IPv4'}${i.kind !== 'ETHERNET' ? ` (${i.kind.toLowerCase()})` : ''}`,
    })),
  ];

  const save = async (e: React.FormEvent) => {
    e.preventDefault();
    if (addressProblem) return;
    const r = await run('lan', () => api.network.updateSettings({ lanInterface: iface, lanAddress: address.trim() }), 'LAN settings saved');
    if (r) onChange();
  };

  const columns: TableColumn<NetworkInterfaceInfo>[] = [
    { id: 'name', header: 'Interface', rowHeader: true, cell: (i) => (
      <span className="sy-row">
        <span className="sy-mono">{i.name}</span>
        {snap.preferred?.name === i.name && <Badge tone="information">LAN</Badge>}
        {i.defaultRoute && <Badge>Default route</Badge>}
      </span>
    ) },
    { id: 'kind', header: 'Type', cell: (i) => i.kind.charAt(0) + i.kind.slice(1).toLowerCase() },
    { id: 'ipv4', header: 'IPv4', cell: (i) => <span className="sy-mono">{i.ipv4.join(', ') || '–'}</span> },
    { id: 'ipv6', header: 'IPv6', cell: (i) => <span className="sy-mono">{i.ipv6.slice(0, 2).join(', ') || '–'}</span> },
    { id: 'mac', header: 'MAC', cell: (i) => <span className="sy-mono">{i.mac ?? '–'}</span> },
    { id: 'state', header: 'State', cell: (i) => <StatusIndicator tone={i.up ? 'success' : 'neutral'}>{i.up ? 'Up' : 'Down'}</StatusIndicator> },
  ];

  return (
    <Card title="LAN interface" subtitle={SOURCE[snap.source]} headerActions={<HealthIndicator status={status.components.interfaces} />}>
      <div className="sy-stack">
        {snap.warnings.map((w) => <MessageStrip key={w} tone="warning">{w}</MessageStrip>)}
        <Form onSubmit={save} aria-label="LAN interface">
          <FormGroup columns={2}>
            <Select label="Preferred LAN interface" value={iface} options={options} onChange={(v) => setIface(v ?? '')}
              description="mDNS is only used on this interface, and DNS records point to its address. Docker bridges and VPNs are never chosen automatically." />
            <Input label="LAN address (optional)" value={address} onChange={(e) => setAddress(e.target.value)} placeholder={snap.primaryAddress ?? '10.251.2.10'}
              error={addressProblem ?? undefined}
              description={addressProblem ? undefined : 'Overrides the detected address. Leave empty to follow the interface, so IP changes update DNS automatically.'} />
          </FormGroup>
          <div><Button type="submit" variant="primary" loading={busy === 'lan'} disabled={!!addressProblem}>Save</Button></div>
        </Form>
        <Table caption="Network interfaces" columns={columns} data={snap.interfaces.filter((i) => !i.loopback)} getRowId={(i) => i.name}
          density="compact" responsive="stack" emptyState="No interfaces found." />
      </div>
    </Card>
  );
}
