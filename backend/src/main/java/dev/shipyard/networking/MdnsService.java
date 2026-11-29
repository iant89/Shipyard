package dev.shipyard.networking;

import dev.shipyard.config.PlatformProperties;
import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Advertises this server with mDNS: {@code <hostname>.local} and the DNS-SD service
 * {@code _shipyard._tcp.local} with TXT metadata (version, serverId, hostname, protocol, api),
 * on the selected LAN interface only. Shipyard keeps working when mDNS does not.
 */
@Service
public class MdnsService {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(MdnsService.class);
    public static final String SERVICE_TYPE = "_shipyard._tcp";

    /** What the UI shows. */
    public record View(ComponentStatus status, String provider, String hostname, String hostnameState, String hostnameDetail,
                       String interfaceName, List<String> advertisedServices, int otherResponders, boolean enabled) {}

    private final MdnsProvider provider;
    private final ServerIdentityService identity;
    private final NetworkInterfaceService interfaces;
    private final NetworkSettingsService settings;
    private final NetworkProperties props;
    private final PlatformProperties platform;
    private final EventBus events;
    private volatile Boolean wasRunning;

    public MdnsService(MdnsProvider provider, ServerIdentityService identity, NetworkInterfaceService interfaces, NetworkSettingsService settings,
                       NetworkProperties props, PlatformProperties platform, EventBus events) {
        this.provider = provider;
        this.identity = identity;
        this.interfaces = interfaces;
        this.settings = settings;
        this.props = props;
        this.platform = platform;
        this.events = events;
    }

    public MdnsProvider.Advertisement advertisement() {
        NetworkSettings s = settings.get();
        ServerIdentity id = identity.identity();
        Map<String, String> txt = new LinkedHashMap<>();
        txt.put("version", version());
        txt.put("serverId", id.id());
        txt.put("hostname", id.hostname());
        txt.put("protocol", protocol());
        txt.put("api", "v1");
        if (id.fqdn() != null) txt.put("fqdn", id.fqdn());
        List<MdnsProvider.ServiceAdvertisement> services = List.of(
                new MdnsProvider.ServiceAdvertisement("Shipyard on " + id.hostname(), SERVICE_TYPE, port(), txt));
        // Only the selected LAN interface, unless none could be determined (then the provider's default: LAN interfaces, no bridges).
        List<String> ifaces = interfaces.getPreferredInterface().map(i -> List.of(i.name())).orElse(List.of());
        return new MdnsProvider.Advertisement(s.automaticMdns(), id.hostname(), ifaces, services,
                s.automaticDiscovery() ? List.of(SERVICE_TYPE) : List.of(), id.id());
    }

    /** Writes the advertisement (idempotent) and reports start/stop transitions. */
    public void apply() {
        lock.lock();
        try {
            try {
                provider.apply(advertisement());
            } catch (RuntimeException e) {
                log.warn("[MDNS] Could not update the advertisement: {}", e.getMessage());
            }
            checkTransitions();
        } finally {
            lock.unlock();
        }
    }

    /** Announce again now, e.g. after the address changed, so other devices' caches update at once. */
    public void reannounce() {
        if (settings.get().automaticMdns()) provider.reannounce();
    }

    public void checkTransitions() {
        boolean running = settings.get().automaticMdns() && provider.status().running();
        Boolean was = wasRunning;
        wasRunning = running;
        if (was != null && was == running) return;
        if (was == null && !running) return;
        ServerIdentity id = identity.identity();
        if (running) log.info("[MDNS] Advertisement started: hostname={}", id.mdnsHostname());
        else log.info("[MDNS] Advertisement stopped: hostname={}", id.mdnsHostname());
        events.publish(running ? EventTypes.MDNS_STARTED : EventTypes.MDNS_STOPPED, null, null, Map.of("hostname", id.mdnsHostname()));
    }

    public View view() {
        NetworkSettings s = settings.get();
        MdnsProvider.Status st;
        try {
            st = provider.status();
        } catch (RuntimeException e) {
            st = new MdnsProvider.Status(false, e.getMessage(), null, null, "DISABLED", 0, List.of(), List.of(), null, List.of());
        }
        ServerIdentity id = identity.identity();
        ComponentStatus status;
        if (!s.automaticMdns()) status = ComponentStatus.of(ComponentHealth.DISABLED, "mDNS advertisement is off");
        else if (!st.running()) status = ComponentStatus.of(ComponentHealth.DEGRADED, st.detail() + "; Shipyard keeps working without mDNS");
        else if ("CONFLICT".equals(st.hostnameState())) {
            status = ComponentStatus.of(ComponentHealth.DEGRADED, id.mdnsHostname() + " is used by another device on the network");
        } else status = ComponentStatus.of(ComponentHealth.HEALTHY, "Running");
        String detail = switch (st.hostnameState() == null ? "" : st.hostnameState()) {
            case "PUBLISHED" -> "Published by Shipyard";
            case "SYSTEM" -> "Already published by the host (Avahi or systemd-resolved); Shipyard leaves it alone";
            case "CONFLICT" -> "Another device answers for this name; choose another hostname";
            case "PROBING" -> "Checking that the name is free";
            default -> s.automaticMdns() ? "Not published" : "mDNS is off";
        };
        return new View(status, provider.name(), id.mdnsHostname(), st.hostnameState(), detail,
                interfaces.getPreferredInterface().map(NetworkInterfaceInfo::name).orElse(null), st.services(), st.otherResponders(), s.automaticMdns());
    }

    String version() {
        String v = getClass().getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    /** The advertised protocol: configured, else https when Shipyard serves HTTPS, else http. */
    String protocol() {
        if (props.advertisedProtocol() != null && !props.advertisedProtocol().isBlank()) return props.advertisedProtocol().strip();
        URI u = publicUri();
        if (u != null && u.getScheme() != null && !"localhost".equals(u.getHost())) return u.getScheme();
        return platform.https() ? "https" : "http";
    }

    /** The advertised port: configured, else the public URL's, else 443/80 behind Caddy. */
    int port() {
        if (props.advertisedPort() != null && props.advertisedPort() > 0) return props.advertisedPort();
        URI u = publicUri();
        if (u != null && u.getHost() != null && !"localhost".equals(u.getHost())) {
            if (u.getPort() > 0) return u.getPort();
            return "https".equals(u.getScheme()) ? 443 : 80;
        }
        return platform.https() ? 443 : 8080;
    }

    private URI publicUri() {
        try {
            return URI.create(platform.publicUrlNoSlash());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
