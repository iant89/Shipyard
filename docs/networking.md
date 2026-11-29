# Networking: local DNS, mDNS and service discovery

Shipyard gives every application a friendly name on the LAN and keeps DNS, mDNS and the
reverse proxy in step with what is deployed. The three jobs are kept apart:

| Mechanism | Used for | Example |
| --- | --- | --- |
| mDNS / DNS-SD | This server's identity and discovering other Shipyard servers | `saturn.local`, `_shipyard._tcp.local` |
| Local DNS | Application and management hostnames | `grafana.saturn.home.arpa` |
| Reverse proxy (Caddy) | Routing a hostname to a container, TLS, ports | `grafana.saturn.home.arpa` → `shipyard-grafana-web-3:3000` |

```
 Client ──DNS──► Local DNS (Pi-hole / dnsmasq / your router)
   │                 grafana.saturn.home.arpa → 10.251.2.10
   └──HTTP, Host: grafana.saturn.home.arpa──► Caddy on 10.251.2.10 ──► container on the shipyard network
```

Shipyard works without any of it: if mDNS or DNS is unavailable, applications keep running and
the Networking page shows the component as **Degraded** or **Unavailable**.

## Names

- **Server hostname**: `saturn` (Settings → Networking → Server identity; by default the operating
  system's hostname, lowercased and made DNS-safe).
- **mDNS**: `saturn.local`.
- **FQDN**: `saturn.home.arpa`. The domain is configurable; `home.arpa` (RFC 8375) is the default.
  `.local` is refused for DNS: it belongs to mDNS.
- **Applications**: `<slug>.<server>.<domain>`, e.g. `my-application.saturn.home.arpa`. Change one under
  the application's *Domains* tab → *Local network hostname* → *Edit hostname* (any name in your
  DNS, e.g. `media.home.arpa`). A custom name is never regenerated; generated names follow a server
  rename or domain change. Conflicts with other applications, domains, the server's own names, records
  already in the DNS provider and proxy routes are refused, never overwritten.
- **Management hostname**: `shipyard.saturn.home.arpa` serves the Shipyard UI (can be turned off).
- **Server ID**: a UUID created once and stored in the database; it never changes with the address.

## The LAN interface

Shipyard runs in a bridged container and cannot see the host's interfaces. The network agent (the
`mdns` compose service, on the host network) reports them: names (`enp3s0`, `eno1`, `wlp2s0` — `eth0`
is never assumed), IPv4/IPv6 addresses, MAC, state and the default route. Shipyard picks the
default-route interface when it is a wired or wireless LAN interface with a private address; Docker
bridges, VPNs and virtual interfaces are only used when you choose them. If the agent is not running,
Shipyard cannot know the LAN address and writes no DNS records until you set one.

The address is checked every 30 seconds. When it changes, Shipyard updates every DNS record it owns,
asks the agent to announce again, verifies DNS and the proxy routes, records the change in Activity
and publishes `network.ip.changed`. Hostnames stay the same, so nothing stores the server's IP.

## DNS providers

Shipyard owns the desired records; the provider holds the actual ones. The `DnsRecordManager` only
creates a record when the provider has none for that name, only changes or deletes records whose value
Shipyard wrote, and never touches anything else: a different existing record is a **Conflict**, an
identical one is tracked as *not managed*. Provider records are cached for a minute.

### Pi-hole

Choose *Pi-hole*, enter its URL (e.g. `http://pi.hole`) and the web password or an app password
(Pi-hole v6), or the API token (v5). The secret is stored encrypted with `database/secret.key` and is
never returned by the API or written to logs. Records appear under *Local DNS → DNS Records* in Pi-hole.

### dnsmasq (or anything that reads hosts files)

Choose *dnsmasq*. Shipyard writes `<data>/dns/shipyard.hosts` (configurable) and only between its
`# BEGIN shipyard` / `# END shipyard` markers; other lines are kept. Add to dnsmasq's configuration:

```
hostsdir=/var/lib/shipyard/dns      # re-read automatically on change
```

(`addn-hosts=/var/lib/shipyard/dns/shipyard.hosts` also works but needs `SIGHUP` after changes.)

### Manual

The default. Shipyard lists the records it would create (with a *copy as hosts file* button); add them
to your router or DNS server, or add one wildcard record `*.saturn.home.arpa → 10.251.2.10`.

## mDNS and Avahi

The agent answers mDNS on the selected LAN interface only. Before it publishes `saturn.local` it asks
for the name; if another responder on the host (Avahi, systemd-resolved) already answers, Shipyard leaves
the name to it, and if another device answers, the name is reported as a conflict. It shares UDP 5353
with `avahi-daemon` and never edits Avahi's configuration. Avahi is optional: for name resolution on a
Linux client install `avahi-daemon avahi-utils libnss-mdns`.

The service `_shipyard._tcp.local` is advertised with SRV (`saturn.local`, port) and TXT records:
`version`, `serverId`, `hostname`, `protocol`, `api=v1`, `fqdn`.

## Service discovery and security

The agent browses for `_shipyard._tcp` every 30 seconds. A discovered server is **Online**, becomes
**Offline** only after the configured timeout (120 s by default) or when it says goodbye, and is
**Unknown** while the agent is not running. Discovery is only a hint: no server is trusted, contacted
with credentials or managed because it was discovered. DNS records for management hostnames live in your
local DNS server only; Shipyard does not support public DNS providers.

## Deployment and removal

```
deploy → start → health check → switch traffic (RUNNING)
       → hostname → DNS record (DNS_CREATED) → proxy route (PROXY_CREATED)
       → validate (Caddy /adapt) and reload (PROXY_VALIDATED) → HTTP check through Caddy (READY)
```

- Proxy route fails to validate or reload → the route is undone and the DNS record created for it is deleted.
- DNS fails → the hostname is not routed.
- Either way the application keeps running; its network state is **Degraded** with the reason, shown in
  the deployment log and the *Domains* tab, and the reconciler retries.

Removing an application removes its proxy route, then the DNS records Shipyard owns, then the hostname.

## Reconciliation

The `NetworkingReconciler` runs at startup (identity → interfaces → mDNS → DNS provider → applications →
DNS records → proxy routes; each step may fail on its own) and then in the background: address and mDNS
every 30 s, DNS every 60 s, proxy routes every 30 s (`SHIPYARD_NETWORK_*_CHECK_SECONDS`). It is
idempotent: a run with nothing to change makes no provider writes and no reloads. Settings → Networking →
*Reconcile now* runs everything at once.

## Network agent protocol

Shipyard and the agent share `<data>/mdns/`:

| File | Writer | Content |
| --- | --- | --- |
| `config.json` | Shipyard | hostname, interfaces, services to advertise, types to browse, serverId |
| `hostnames` | Shipyard | `.local` names of running applications, one per line |
| `browse`, `announce` | Shipyard | Signals: browse now / announce again (deleted by the agent) |
| `status` | agent | Heartbeat every 10 s: host interfaces, default route, OS hostname, hostname state |
| `discovered.json` | agent | Browse results |

## API and events

All under `/api`, administrators only.

| Method | Path |
| --- | --- |
| GET | `/api/network`, `/api/network/interfaces`, `/api/network/identity`, `/api/network/settings` |
| PUT | `/api/network/identity`, `/api/network/settings` |
| GET / POST | `/api/network/dns`, `/api/network/dns/test`, `/api/network/dns/records`, `/api/network/dns/reconcile` |
| GET / POST | `/api/network/mdns`, `/api/network/mdns/start`, `/api/network/mdns/stop` |
| GET / POST | `/api/network/discovery`, `/api/network/discovery/refresh` |
| GET / POST | `/api/network/proxy`, `/api/network/proxy/reconcile`, `/api/network/reconcile` |
| GET / PUT | `/api/applications/{id}/network` |
| POST | `/api/applications/{id}/network/check`, `/api/applications/{id}/network/test` |

Events on the existing event stream (`/api/events`): `network.server.changed`, `network.interface.changed`,
`network.ip.changed`, `network.mdns.started`, `network.mdns.stopped`, `network.mdns.service.added`,
`network.mdns.service.removed`, `network.dns.provider.connected`, `network.dns.provider.disconnected`,
`network.dns.record.created|updated|deleted`, `network.proxy.route.created|updated|removed`,
`network.proxy.reloaded`, `network.status.changed`. The UI refreshes on them instead of polling.

Logs are tagged `[NETWORK]`, `[MDNS]`, `[DNS]` and `[PROXY]`; credentials are never logged.
