import type {
  ApplicationNetwork, ComponentHealth, ComponentStatus, DiscoveredServer, DnsRecordView, InterfaceSnapshot, MdnsView, NetworkInterfaceInfo,
  NetworkSettings, NetworkSettingsPatch, NetworkStatus, ProxyRouteView, ProxyView, ServerIdentity,
} from '../services/types';

/** What the networking simulation needs to know about a demo application. */
export interface DemoAppInfo {
  id: string;
  slug: string;
  name: string;
  status: string;
  deployed: boolean;
  /** container:port, or null for a static site */
  internal: string | null;
  internalPort: number | null;
}

export interface DemoNetworkContext {
  apps: () => DemoAppInfo[];
  updateInternalPort: (applicationId: string, port: number) => void;
  emit: (type: string, applicationId: string | null, data?: Record<string, unknown>) => void;
  record: (action: string, resourceType: string, resourceId: string | null, metadata?: Record<string, unknown>) => void;
}

class DemoError extends Error {
  constructor(public status: number, message: string) {
    super(message);
  }
}

const SERVER_ID = '9b0f7a8c-4d2e-4f61-9a3b-6c1d2e3f4a5b';
const at = () => new Date().toISOString();
const status = (health: ComponentHealth, message: string): ComponentStatus => ({ health, message, checkedAt: at() });

const IFACES: NetworkInterfaceInfo[] = [
  { name: 'enp3s0', index: 2, up: true, loopback: false, multicast: true, mac: '3c:7c:3f:1a:2b:01', ipv4: ['10.251.2.10/24'],
    ipv6: ['fe80::3e7c:3fff:fe1a:2b01/64'], defaultRoute: true, kind: 'ETHERNET', candidate: true },
  { name: 'enp4s0', index: 3, up: false, loopback: false, multicast: true, mac: '3c:7c:3f:1a:2b:02', ipv4: [], ipv6: [], defaultRoute: false, kind: 'ETHERNET', candidate: false },
  { name: 'wlp2s0', index: 4, up: true, loopback: false, multicast: true, mac: '9c:b6:d0:11:22:33', ipv4: ['192.168.20.41/24'], ipv6: [], defaultRoute: false, kind: 'WIFI', candidate: true },
  { name: 'docker0', index: 5, up: true, loopback: false, multicast: true, mac: '02:42:9a:00:00:01', ipv4: ['172.17.0.1/16'], ipv6: [], defaultRoute: false, kind: 'DOCKER', candidate: false },
  { name: 'tailscale0', index: 6, up: true, loopback: false, multicast: false, mac: null, ipv4: ['100.101.12.7/32'], ipv6: [], defaultRoute: false, kind: 'VPN', candidate: false },
];

interface HostnameState { hostname: string; custom: boolean; enabled: boolean }

/** A simulated networking subsystem for the GitHub Pages demo: Pi-hole, Caddy routes, two other servers. */
export function createDemoNetwork(ctx: DemoNetworkContext) {
  let configuredHostname: string | null = null;
  const settings: NetworkSettings = {
    dnsDomain: 'home.arpa', lanInterface: null, lanAddress: null, dnsProvider: 'pihole', piholeUrl: 'http://pi.hole', piholePasswordSet: true,
    dnsmasqHostsFile: '/var/lib/shipyard/dns/shipyard.hosts', automaticDns: true, automaticMdns: true, automaticDiscovery: true,
    applicationHostnames: true, managementHostname: true, discoveryOfflineSeconds: 120,
  };
  const hostnames = new Map<string, HostnameState>();
  const foreign: DnsRecordView[] = [{ id: 'rec-nas', hostname: 'nas.home.arpa', type: 'A', value: '10.251.2.4', application: null, applicationId: null,
    status: 'ACTIVE', detail: 'Existing record, not managed by Shipyard', managed: false, provider: 'pihole', updatedAt: at() }];
  const servers: DiscoveredServer[] = [
    { serverId: '1f2e3d4c-0000-4000-8000-00000000a001', name: 'Shipyard on jupiter', hostname: 'jupiter', mdnsHostname: 'jupiter.local',
      ipAddresses: ['10.251.2.20'], port: 443, version: '1.0.0', protocol: 'https', api: 'v1', fqdn: 'jupiter.home.arpa', services: ['_shipyard._tcp.local'],
      url: 'https://jupiter.local', firstSeen: new Date(Date.now() - 6 * 86400_000).toISOString(), lastSeen: new Date(Date.now() - 20_000).toISOString(), status: 'ONLINE' },
    { serverId: '1f2e3d4c-0000-4000-8000-00000000a002', name: 'Shipyard on mars', hostname: 'mars', mdnsHostname: 'mars.local',
      ipAddresses: ['10.251.2.31'], port: 8080, version: '0.9.4', protocol: 'http', api: 'v1', fqdn: 'mars.home.arpa', services: ['_shipyard._tcp.local'],
      url: 'http://mars.local:8080', firstSeen: new Date(Date.now() - 30 * 86400_000).toISOString(), lastSeen: new Date(Date.now() - 3 * 3600_000).toISOString(), status: 'OFFLINE' },
  ];
  let lastReconciledAt = at();

  const host = () => configuredHostname ?? 'saturn';
  const fqdn = () => `${host()}.${settings.dnsDomain}`;
  const preferred = () => IFACES.find((i) => i.name === (settings.lanInterface ?? 'enp3s0')) ?? IFACES[0];
  const address = () => settings.lanAddress ?? preferred().ipv4[0]?.split('/')[0] ?? null;
  const generated = (slug: string) => `${slug}.${fqdn()}`;
  const hostnameOf = (a: DemoAppInfo): HostnameState => {
    let h = hostnames.get(a.id);
    if (!h) { h = { hostname: generated(a.slug), custom: false, enabled: true }; hostnames.set(a.id, h); }
    if (!h.custom && h.hostname !== generated(a.slug)) h.hostname = generated(a.slug);
    return h;
  };
  const exposed = (a: DemoAppInfo) => settings.applicationHostnames && a.deployed && hostnameOf(a).enabled;

  const identity = (): ServerIdentity => ({
    id: SERVER_ID, hostname: host(), configured: configuredHostname !== null, osHostname: 'saturn', mdnsHostname: `${host()}.local`,
    dnsDomain: settings.dnsDomain, fqdn: fqdn(), primaryAddress: address(), lanInterface: preferred().name,
    detectedAddresses: ['10.251.2.10', '192.168.20.41'], createdAt: '2026-03-14T09:12:00Z', updatedAt: at(),
  });

  const dnsHealth = () => (!settings.automaticDns ? status('DISABLED', 'Automatic DNS is off')
    : settings.dnsProvider === 'manual' ? status('HEALTHY', 'Manual mode: add the listed records to your DNS server')
      : status('HEALTHY', settings.dnsProvider === 'pihole' ? 'Connected to Pi-hole' : 'Connected to dnsmasq hosts file'));

  const records = (): DnsRecordView[] => {
    const s = settings.dnsProvider === 'manual' ? 'MANUAL' : 'ACTIVE';
    const v = address() ?? '';
    const own = (hostname: string, app: DemoAppInfo | null): DnsRecordView => ({ id: `rec-${hostname}`, hostname, type: 'A', value: v,
      application: app?.name ?? null, applicationId: app?.id ?? null, status: s, detail: null, managed: true, provider: settings.dnsProvider, updatedAt: at() });
    if (!settings.automaticDns) return foreign;
    const list = [own(fqdn(), null)];
    if (settings.managementHostname) list.push(own(`shipyard.${fqdn()}`, null));
    for (const a of ctx.apps()) if (exposed(a)) list.push(own(hostnameOf(a).hostname, a));
    return [...list, ...foreign];
  };

  const routes = (): ProxyRouteView[] => ctx.apps().filter(exposed).map((a) => ({
    id: `route-${a.id}`, hostname: hostnameOf(a).hostname, upstream: a.internal, upstreamPort: a.internalPort,
    protocol: a.internal ? 'http' : 'static', applicationId: a.id,
    application: a.name, enabled: true, tlsEnabled: false, status: 'ACTIVE', detail: null, updatedAt: at(),
  }));

  const interfaces = (): InterfaceSnapshot => ({ source: 'agent', interfaces: IFACES, preferred: preferred(), primaryAddress: address(),
    addressSource: settings.lanAddress ? 'configured' : 'interface', warnings: preferred().up ? [] : [`The selected LAN interface ${preferred().name} is down.`] });

  const mdns = (): MdnsView => ({
    status: settings.automaticMdns ? status('HEALTHY', 'Running') : status('DISABLED', 'mDNS advertisement is off'), provider: 'Shipyard mDNS agent',
    hostname: `${host()}.local`, hostnameState: settings.automaticMdns ? 'SYSTEM' : 'DISABLED',
    hostnameDetail: settings.automaticMdns ? 'Already published by the host (Avahi or systemd-resolved); Shipyard leaves it alone' : 'mDNS is off',
    interfaceName: preferred().name, advertisedServices: settings.automaticMdns ? [`Shipyard on ${host()}._shipyard._tcp.local`] : [], otherResponders: 1,
    enabled: settings.automaticMdns,
  });

  const discoveryStatus = () => (!settings.automaticDiscovery ? status('DISABLED', 'Service discovery is off')
    : status('HEALTHY', `${servers.filter((s) => s.status === 'ONLINE').length} other Shipyard server(s) online`));

  const proxyView = (): ProxyView => ({ provider: 'Caddy', managed: true, status: status('HEALTHY', 'Caddy configuration applied'),
    platformHostnames: settings.managementHostname ? [`shipyard.${fqdn()}`] : [], routes: routes() });

  const networkStatus = (): NetworkStatus => ({
    identity: identity(), settings: { ...settings },
    components: { identity: status('HEALTHY', fqdn()), interfaces: status('HEALTHY', `${preferred().name} ${address()}`), mdns: mdns().status,
      discovery: discoveryStatus(), dns: dnsHealth(), proxy: proxyView().status },
    interfaces: interfaces(), mdns: mdns(), dnsProvider: settings.dnsProvider,
    dnsProviderName: settings.dnsProvider === 'pihole' ? 'Pi-hole' : settings.dnsProvider === 'dnsmasq' ? 'dnsmasq hosts file' : 'Manual (static)',
    dnsAuthoritative: settings.dnsProvider !== 'manual', managedRecords: records().filter((r) => r.managed).length, proxyProvider: 'Caddy',
    proxyRoutes: routes().length, discoveredServers: servers.filter((s) => s.status === 'ONLINE').length,
    managementHostname: settings.managementHostname ? `shipyard.${fqdn()}` : null, lastReconciledAt, lastReconcileErrors: [],
  });

  const view = (a: DemoAppInfo): ApplicationNetwork => {
    const h = hostnameOf(a);
    const on = exposed(a);
    const state = !settings.applicationHostnames || !h.enabled ? 'DISABLED' : !a.deployed ? 'PENDING' : 'READY';
    return {
      applicationId: a.id, hostname: a.deployed || h.custom ? h.hostname : null, custom: h.custom, enabled: h.enabled, generatedHostname: generated(a.slug),
      state, detail: state === 'PENDING' ? 'Assigned on the first deployment' : null, steps: state === 'READY' ? ['DNS_CREATED', 'PROXY_CREATED', 'PROXY_VALIDATED', 'READY'] : [],
      dnsStatus: !settings.automaticDns ? 'DISABLED' : on ? (settings.dnsProvider === 'manual' ? 'MANUAL' : 'ACTIVE') : 'NONE', dnsDetail: null,
      dnsAddress: on ? address() : null, proxyStatus: on ? 'ACTIVE' : 'NONE', proxyDetail: null, internalAddress: a.deployed ? (a.internal ?? 'static site') : null,
      url: on ? `http://${h.hostname}` : null, tlsEnabled: false,
    };
  };

  const findApp = (id: string) => {
    const a = ctx.apps().find((x) => x.id === id);
    if (!a) throw new DemoError(404, 'Application not found');
    return a;
  };
  const conflicts = (id: string, hostname: string): string[] => {
    const out: string[] = [];
    if (!/^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$/.test(hostname)) out.push('Use a full DNS name such as media.home.arpa (lowercase, no spaces or underscores).');
    if (hostname.endsWith('.local')) out.push('.local hostnames are for mDNS; use a name in your DNS domain such as app.home.arpa');
    for (const a of ctx.apps()) if (a.id !== id && hostnames.get(a.id)?.hostname === hostname) out.push(`${hostname} is already used by another application`);
    if (foreign.some((r) => r.hostname === hostname)) out.push(`${hostname} already exists in Pi-hole (points to ${foreign.find((r) => r.hostname === hostname)!.value})`);
    if (hostname === fqdn()) out.push(`${hostname} is this server's own name`);
    return out;
  };

  const patch = (p: NetworkSettingsPatch) => {
    if (p.dnsDomain !== undefined) {
      if (p.dnsDomain === 'local' || p.dnsDomain.endsWith('.local')) throw new DemoError(400, '.local is reserved for mDNS; use a DNS domain such as home.arpa');
      settings.dnsDomain = p.dnsDomain;
    }
    if (p.lanInterface !== undefined) settings.lanInterface = p.lanInterface || null;
    if (p.lanAddress !== undefined) settings.lanAddress = p.lanAddress || null;
    if (p.dnsProvider) settings.dnsProvider = p.dnsProvider;
    if (p.piholeUrl !== undefined) settings.piholeUrl = p.piholeUrl || null;
    if (p.piholePassword) settings.piholePasswordSet = true;
    if (p.clearPiholePassword) settings.piholePasswordSet = false;
    if (p.dnsmasqHostsFile) settings.dnsmasqHostsFile = p.dnsmasqHostsFile;
    for (const k of ['automaticDns', 'automaticMdns', 'automaticDiscovery', 'applicationHostnames', 'managementHostname'] as const) {
      if (p[k] !== undefined) settings[k] = p[k]!;
    }
    if (p.discoveryOfflineSeconds) settings.discoveryOfflineSeconds = p.discoveryOfflineSeconds;
    ctx.record('NETWORK_SETTINGS_CHANGED', 'SERVER', SERVER_ID, { ...p, piholePassword: p.piholePassword ? 'changed' : undefined });
    ctx.emit('network.status.changed', null, { reason: 'settings' });
    return { ...settings };
  };

  return {
    view: (id: string): ApplicationNetwork | null => {
      const a = ctx.apps().find((x) => x.id === id);
      return a ? view(a) : null;
    },
    release: (id: string) => { hostnames.delete(id); },
    api: {
      status: () => networkStatus(),
      interfaces: () => interfaces(),
      identity: () => identity(),
      setHostname: (hostname: string | null) => {
        const h = hostname?.trim() || null;
        if (h && !/^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/.test(h)) throw new DemoError(400, 'Hostname may only contain a-z, 0-9 and inner hyphens');
        configuredHostname = h;
        ctx.record('SERVER_IDENTITY_CHANGED', 'SERVER', SERVER_ID, { hostname: host() });
        ctx.emit('network.server.changed', null, { hostname: host() });
        return identity();
      },
      settings: () => ({ ...settings }),
      updateSettings: patch,
      dns: () => ({ provider: settings.dnsProvider, providerName: networkStatus().dnsProviderName, authoritative: settings.dnsProvider !== 'manual',
        domain: settings.dnsDomain, status: dnsHealth(), managedRecords: networkStatus().managedRecords, automatic: settings.automaticDns }),
      testDns: () => (settings.dnsProvider === 'pihole' ? { ok: true, message: 'Connected to Pi-hole v6 at http://pi.hole (14 local DNS records)' }
        : settings.dnsProvider === 'dnsmasq' ? { ok: true, message: `Writing ${settings.dnsmasqHostsFile}` }
          : { ok: true, message: 'Manual mode: add the records Shipyard lists to your DNS server yourself' }),
      dnsRecords: () => records(),
      reconcileDns: () => { lastReconciledAt = at(); return { created: 0, updated: 0, deleted: 0, conflicts: 0, errors: 0 }; },
      mdns: () => mdns(),
      startMdns: () => { patch({ automaticMdns: true }); ctx.emit('network.mdns.started', null, {}); return mdns(); },
      stopMdns: () => { patch({ automaticMdns: false }); ctx.emit('network.mdns.stopped', null, {}); return mdns(); },
      discovery: () => ({ status: discoveryStatus(), servers: settings.automaticDiscovery ? servers : [] }),
      refreshDiscovery: () => {
        servers[0].lastSeen = at();
        return { status: discoveryStatus(), servers: settings.automaticDiscovery ? servers : [] };
      },
      proxy: () => proxyView(),
      reconcileProxy: () => proxyView(),
      updateProxyRoutePort: (routeId: string, upstreamPort: number) => {
        if (!Number.isInteger(upstreamPort) || upstreamPort < 1 || upstreamPort > 65535) {
          throw new DemoError(400, 'Upstream port must be between 1 and 65535');
        }
        const route = routes().find((r) => r.id === routeId);
        if (!route || route.protocol !== 'http' || route.upstream == null) throw new DemoError(404, 'Editable application route not found');
        ctx.updateInternalPort(route.applicationId, upstreamPort);
        ctx.record('APPLICATION_PROXY_ROUTE_CHANGED', 'APPLICATION', route.applicationId,
          { hostname: route.hostname, oldUpstreamPort: route.upstreamPort, upstreamPort });
        ctx.emit('network.proxy.route.updated', route.applicationId, { routeId, upstreamPort });
        return routes().find((r) => r.id === routeId)!;
      },
      reconcile: () => { lastReconciledAt = at(); ctx.emit('network.status.changed', null, { reason: 'reconcile' }); return networkStatus(); },
      application: (id: string) => view(findApp(id)),
      updateApplication: (id: string, body: { hostname?: string; enabled?: boolean }) => {
        const a = findApp(id);
        const h = hostnameOf(a);
        if (body.hostname !== undefined) {
          const next = body.hostname.trim() || generated(a.slug);
          if (next !== h.hostname) {
            const c = conflicts(id, next);
            if (c.length) throw new DemoError(409, c.join('; '));
          }
          h.hostname = next;
          h.custom = next !== generated(a.slug);
        }
        if (body.enabled !== undefined) h.enabled = body.enabled;
        ctx.record('APPLICATION_HOSTNAME_CHANGED', 'APPLICATION', id, { new: h.hostname, enabled: h.enabled });
        ctx.emit('network.status.changed', id, { applicationId: id });
        return view(a);
      },
      checkHostname: (id: string, hostname: string) => {
        const c = conflicts(id, hostname);
        return { hostname, available: c.length === 0, problems: c };
      },
      testApplication: (id: string) => view(findApp(id)),
    },
  };
}
