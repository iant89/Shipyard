package dev.shipyard.networking;

import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Live registry of Shipyard servers on the LAN, from the mDNS provider's browse results.
 * A server is OFFLINE only after the configured timeout without an answer (or when it says
 * goodbye), never because one query went unanswered.
 */
@Service
public class ServiceDiscoveryService {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(ServiceDiscoveryService.class);
    /** Servers offline this long are dropped from the registry. */
    private static final long FORGET_SECONDS = 7 * 24 * 3600;

    private final MdnsProvider provider;
    private final ServerIdentityService identity;
    private final NetworkSettingsService settings;
    private final EventBus events;
    private final Map<String, DiscoveredServer> registry = new ConcurrentHashMap<>();
    private volatile boolean stopped;

    public ServiceDiscoveryService(MdnsProvider provider, ServerIdentityService identity, NetworkSettingsService settings, EventBus events) {
        this.provider = provider;
        this.identity = identity;
        this.settings = settings;
        this.events = events;
    }

    /** Other Shipyard servers, newest first (this server excluded). */
    public List<DiscoveredServer> discoverShipyardServers() {
        return registry.values().stream().sorted(Comparator.comparing(DiscoveredServer::name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    /** All service instances the provider has seen (any browsed type, including this server's). */
    public List<MdnsProvider.ServiceInstance> discoverServices() {
        try {
            return provider.browseResults();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    public Optional<DiscoveredServer> server(String serverId) {
        return Optional.ofNullable(registry.get(serverId));
    }

    /** Addresses of a discovered .local hostname, else the system resolver's answer. */
    public List<String> resolveHostname(String hostname) {
        for (DiscoveredServer s : registry.values()) {
            if (hostname.equalsIgnoreCase(s.mdnsHostname()) || hostname.equalsIgnoreCase(s.fqdn())) return s.ipAddresses();
        }
        try {
            List<String> out = new ArrayList<>();
            for (InetAddress a : InetAddress.getAllByName(hostname)) out.add(a.getHostAddress());
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Updates the registry from the latest browse results; publishes added/removed events. Idempotent. */
    public List<DiscoveredServer> monitorServices() {
        lock.lock();
        try {
            if (stopped || !settings.get().automaticDiscovery()) {
                return discoverShipyardServers();
            }
            boolean running;
            List<MdnsProvider.ServiceInstance> seen;
            try {
                running = provider.status().running();
                seen = provider.browseResults();
            } catch (RuntimeException e) {
                running = false;
                seen = List.of();
            }
            String self = identity.serverId();
            long now = Instant.now().getEpochSecond();
            long timeout = settings.get().discoveryOfflineSeconds();
            Map<String, DiscoveredServer> next = new LinkedHashMap<>();
            for (MdnsProvider.ServiceInstance s : seen) {
                if (!MdnsService.SERVICE_TYPE.concat(".local").equalsIgnoreCase(s.type())) continue;
                String id = s.txt().getOrDefault("serverId", s.name());
                if (id.equals(self)) continue;
                DiscoveredServer prev = registry.get(id);
                String status;
                if (!running) status = "UNKNOWN";
                else if (s.goodbye() || now - s.lastSeenEpochSeconds() > timeout) status = "OFFLINE";
                else status = "ONLINE";
                String host = s.host();
                String hostname = s.txt().getOrDefault("hostname", host == null ? s.instance() : host.replaceFirst("\\.local$", ""));
                String protocol = s.txt().getOrDefault("protocol", "http");
                String target = s.addresses().isEmpty() ? host : s.addresses().get(0);
                String url = target == null ? null : protocol + "://" + (host != null ? host : target) + (defaultPort(protocol, s.port()) ? "" : ":" + s.port());
                DiscoveredServer d = new DiscoveredServer(id, s.instance(), hostname, host, s.addresses(), s.port(), s.txt().get("version"), protocol,
                        s.txt().get("api"), s.txt().get("fqdn"), List.of(s.type()), url,
                        prev == null ? Instant.ofEpochSecond(s.lastSeenEpochSeconds()).toString() : prev.firstSeen(),
                        Instant.ofEpochSecond(s.lastSeenEpochSeconds()).toString(), status);
                if (now - s.lastSeenEpochSeconds() > FORGET_SECONDS) continue;
                next.put(id, d);
            }
            for (Map.Entry<String, DiscoveredServer> e : next.entrySet()) {
                DiscoveredServer prev = registry.get(e.getKey());
                DiscoveredServer d = e.getValue();
                if (prev == null || (!"ONLINE".equals(prev.status()) && "ONLINE".equals(d.status()))) {
                    if ("ONLINE".equals(d.status())) {
                        log.info("[MDNS] Service added: {} ({}) at {}", d.name(), d.mdnsHostname(), d.ipAddresses());
                        events.publish(EventTypes.MDNS_SERVICE_ADDED, null, null, payload(d));
                    }
                } else if ("ONLINE".equals(prev.status()) && "OFFLINE".equals(d.status())) {
                    log.info("[MDNS] Service removed: {} ({})", d.name(), d.mdnsHostname());
                    events.publish(EventTypes.MDNS_SERVICE_REMOVED, null, null, payload(d));
                }
            }
            // Instances the agent forgot (e.g. it restarted) stay in the registry until they time out.
            for (Map.Entry<String, DiscoveredServer> e : registry.entrySet()) {
                if (next.containsKey(e.getKey())) continue;
                DiscoveredServer prev = e.getValue();
                long last = Instant.parse(prev.lastSeen()).getEpochSecond();
                if (now - last > FORGET_SECONDS) continue;
                String status = !running ? "UNKNOWN" : now - last > timeout ? "OFFLINE" : prev.status();
                if ("ONLINE".equals(prev.status()) && "OFFLINE".equals(status)) {
                    events.publish(EventTypes.MDNS_SERVICE_REMOVED, null, null, payload(prev));
                }
                next.put(e.getKey(), withStatus(prev, status));
            }
            registry.clear();
            registry.putAll(next);
            return discoverShipyardServers();
        } finally {
            lock.unlock();
        }
    }

    /** Browse now (the provider answers within a few seconds), then update the registry. */
    public List<DiscoveredServer> refresh() {
        try {
            provider.requestBrowse();
        } catch (RuntimeException ignored) {
            // the next interval browses anyway
        }
        return monitorServices();
    }

    public void stopDiscovery() {
        stopped = true;
    }

    public void startDiscovery() {
        stopped = false;
    }

    public boolean running() {
        return !stopped && settings.get().automaticDiscovery();
    }

    public ComponentStatus status() {
        if (!running()) return ComponentStatus.of(ComponentHealth.DISABLED, "Service discovery is off");
        boolean agent;
        try {
            agent = provider.status().running();
        } catch (RuntimeException e) {
            agent = false;
        }
        if (!agent) return ComponentStatus.of(ComponentHealth.DEGRADED, "The mDNS agent is not running: other servers cannot be discovered");
        long online = registry.values().stream().filter(s -> "ONLINE".equals(s.status())).count();
        return ComponentStatus.of(ComponentHealth.HEALTHY, online + " other Shipyard server(s) online");
    }

    private static boolean defaultPort(String protocol, int port) {
        return ("https".equals(protocol) && port == 443) || ("http".equals(protocol) && port == 80);
    }

    private static DiscoveredServer withStatus(DiscoveredServer d, String status) {
        return new DiscoveredServer(d.serverId(), d.name(), d.hostname(), d.mdnsHostname(), d.ipAddresses(), d.port(), d.version(), d.protocol(),
                d.api(), d.fqdn(), d.services(), d.url(), d.firstSeen(), d.lastSeen(), status);
    }

    private static Map<String, Object> payload(DiscoveredServer d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("serverId", d.serverId());
        m.put("name", d.name());
        m.put("hostname", d.mdnsHostname());
        m.put("addresses", d.ipAddresses());
        m.put("status", d.status());
        return m;
    }
}
