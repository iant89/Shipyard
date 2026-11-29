package dev.shipyard.networking;

import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * The host's network interfaces and the LAN interface/address Shipyard uses.
 *
 * <p>Shipyard runs in a bridged container, where it only sees its own Docker interfaces.
 * The host's real interfaces (enp3s0, eno1, wlp2s0, …) come from the network agent on the
 * host network. Without the agent, a Shipyard running directly on the host scans its own
 * interfaces; inside a container that scan is the container's view and is never used for
 * DNS records (configure a LAN address instead). eth0 is never assumed.
 */
@Service
public class NetworkInterfaceService {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(NetworkInterfaceService.class);

    /** IP_ADDRESS_CHANGED payload. */
    public record AddressChange(String interfaceName, String oldAddress, String newAddress, String oldInterface) {}

    /** Detected state: where it came from (agent, local, container, none), interfaces, and the chosen LAN interface and address. */
    public record Snapshot(String source, List<NetworkInterfaceInfo> interfaces, NetworkInterfaceInfo preferred, String primaryAddress,
                           String addressSource, List<String> warnings) {}

    private final MdnsProvider mdns;
    private final NetworkSettingsService settings;
    private final EventBus events;
    private final Supplier<List<NetworkInterfaceInfo>> localScan;
    private final boolean containerized;
    private final List<Consumer<AddressChange>> listeners = new CopyOnWriteArrayList<>();
    private volatile Snapshot last;

    @Autowired
    public NetworkInterfaceService(MdnsProvider mdns, NetworkSettingsService settings, EventBus events) {
        this(mdns, settings, events, NetworkInterfaceService::scanLocal, Files.exists(Path.of("/.dockerenv")));
    }

    NetworkInterfaceService(MdnsProvider mdns, NetworkSettingsService settings, EventBus events,
                            Supplier<List<NetworkInterfaceInfo>> localScan, boolean containerized) {
        this.mdns = mdns;
        this.settings = settings;
        this.events = events;
        this.localScan = localScan;
        this.containerized = containerized;
    }

    // ------------------------------------------------------------------ queries

    /** Re-reads the interfaces (cheap: a file or a local scan). */
    public Snapshot detectInterfaces() {
        NetworkSettings s = settings.get();
        List<String> warnings = new ArrayList<>();
        String source;
        List<NetworkInterfaceInfo> all;
        MdnsProvider.Status agent = safeStatus();
        if (agent != null && agent.running() && !agent.interfaces().isEmpty()) {
            source = "agent";
            all = agent.interfaces();
        } else if (containerized) {
            source = "container";
            all = localScan.get();
            warnings.add("The host's interfaces are unknown: the mDNS agent is not running and Shipyard only sees its own container."
                    + " Start the mdns service or set a LAN address.");
        } else {
            source = "local";
            all = localScan.get();
        }
        all = all.stream().sorted(Comparator.comparing(NetworkInterfaceInfo::index)).toList();
        NetworkInterfaceInfo preferred = choose(all, s.lanInterface(), !source.equals("container"), warnings);
        String address;
        String addressSource;
        if (s.lanAddress() != null) {
            address = s.lanAddress();
            addressSource = "configured";
        } else if (preferred != null && !source.equals("container")) {
            address = preferred.firstIpv4();
            addressSource = "interface";
        } else {
            address = null;
            addressSource = "unknown";
        }
        if (address != null && !NetworkInterfaceInfo.isPrivate(address)) {
            warnings.add("The LAN address " + address + " is a public address. Shipyard's local DNS records will point to it;"
                    + " check that " + (preferred == null ? "the selected interface" : preferred.name()) + " is the LAN and not the WAN interface.");
        }
        return new Snapshot(source, all, preferred, address, addressSource, List.copyOf(warnings));
    }

    /** The last snapshot (detecting once if there is none yet). */
    public Snapshot current() {
        Snapshot s = last;
        if (s == null) {
            s = detectInterfaces();
            last = s;
        }
        return s;
    }

    public List<NetworkInterfaceInfo> getActiveInterfaces() {
        return current().interfaces().stream().filter(i -> i.up() && !i.loopback() && !i.ipv4().isEmpty()).toList();
    }

    public Optional<NetworkInterfaceInfo> getPreferredInterface() {
        return Optional.ofNullable(current().preferred());
    }

    public List<String> getIPv4Addresses() {
        return getPreferredInterface().map(NetworkInterfaceInfo::ipv4Addresses).orElse(List.of());
    }

    public List<String> getIPv6Addresses() {
        return getPreferredInterface().map(NetworkInterfaceInfo::ipv6Addresses).orElse(List.of());
    }

    /** The address DNS records point to; null when unknown (no DNS records are written then). */
    public String primaryAddress() {
        return current().primaryAddress();
    }

    // ------------------------------------------------------------------ monitoring

    public void addListener(Consumer<AddressChange> listener) {
        listeners.add(listener);
    }

    /**
     * Detects interface and address changes since the last call, publishes
     * NETWORK_INTERFACE_CHANGED / IP_ADDRESS_CHANGED and notifies listeners.
     * Returns the change, or null when nothing changed (the first call only records the state).
     */
    public AddressChange monitorChanges() {
        lock.lock();
        try {
            Snapshot previous = last;
            Snapshot now = detectInterfaces();
            last = now;
            if (previous == null) return null;
            if (!names(previous).equals(names(now))) {
                log.info("[NETWORK] Interfaces changed: {} -> {}", names(previous).keySet(), names(now).keySet());
                events.publish(EventTypes.NETWORK_INTERFACE_CHANGED, null, null, Map.of("interfaces", names(now)));
            }
            String oldIface = previous.preferred() == null ? null : previous.preferred().name();
            String newIface = now.preferred() == null ? null : now.preferred().name();
            if (Objects.equals(previous.primaryAddress(), now.primaryAddress()) && Objects.equals(oldIface, newIface)) return null;
            AddressChange change = new AddressChange(newIface, previous.primaryAddress(), now.primaryAddress(), oldIface);
            log.info("[NETWORK] IP address changed: interface={} old={} new={}", newIface, previous.primaryAddress(), now.primaryAddress());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("interface", newIface);
            payload.put("oldAddress", previous.primaryAddress());
            payload.put("newAddress", now.primaryAddress());
            events.publish(EventTypes.IP_ADDRESS_CHANGED, null, null, payload);
            for (Consumer<AddressChange> l : listeners) {
                try {
                    l.accept(change);
                } catch (RuntimeException e) {
                    log.warn("[NETWORK] Address change listener failed", e);
                }
            }
            return change;
        } finally {
            lock.unlock();
        }
    }

    /** Forgets the last snapshot so the next read re-detects (after a settings change). */
    public void invalidate() {
        last = null;
    }

    // ------------------------------------------------------------------ selection

    /**
     * The configured interface when it exists; otherwise the default-route interface if it is a
     * LAN interface with a private address; otherwise the first wired, then wireless candidate.
     * Docker bridges, VPNs and virtual interfaces are only used when explicitly configured.
     */
    static NetworkInterfaceInfo choose(List<NetworkInterfaceInfo> all, String configured, boolean trustworthy, List<String> warnings) {
        if (configured != null) {
            for (NetworkInterfaceInfo i : all) {
                if (!i.name().equals(configured)) continue;
                if (!i.up()) warnings.add("The selected LAN interface " + configured + " is down.");
                else if (i.firstIpv4() == null) warnings.add("The selected LAN interface " + configured + " has no IPv4 address.");
                return i;
            }
            if (trustworthy) warnings.add("The selected LAN interface " + configured + " does not exist on this host; choosing one automatically.");
        }
        if (!trustworthy) return null;
        List<NetworkInterfaceInfo> candidates = all.stream().filter(NetworkInterfaceInfo::candidate).toList();
        if (candidates.isEmpty()) {
            warnings.add("No LAN interface with an IPv4 address was found.");
            return null;
        }
        Optional<NetworkInterfaceInfo> route = candidates.stream()
                .filter(i -> i.defaultRoute() && NetworkInterfaceInfo.isPrivate(i.firstIpv4())).findFirst();
        if (route.isPresent()) return route.get();
        Optional<NetworkInterfaceInfo> privateWired = candidates.stream()
                .filter(i -> NetworkInterfaceInfo.isPrivate(i.firstIpv4()))
                .min(Comparator.comparingInt(i -> i.kind().equals("ETHERNET") ? 0 : i.kind().equals("WIFI") ? 1 : 2));
        if (privateWired.isPresent()) return privateWired.get();
        return candidates.stream().filter(NetworkInterfaceInfo::defaultRoute).findFirst().orElse(candidates.get(0));
    }

    private MdnsProvider.Status safeStatus() {
        try {
            return mdns.status();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, List<String>> names(Snapshot s) {
        Map<String, List<String>> m = new LinkedHashMap<>();
        for (NetworkInterfaceInfo i : s.interfaces()) if (i.up() && !i.loopback()) m.put(i.name(), i.ipv4());
        return m;
    }

    /** This process's own interfaces (the host's when Shipyard runs directly on it). */
    static List<NetworkInterfaceInfo> scanLocal() {
        List<NetworkInterfaceInfo> out = new ArrayList<>();
        String defaultRoute = dev.shipyard.mdns.MdnsResponder.defaultRouteInterface(Path.of("/proc/net/route"));
        try {
            for (NetworkInterface iface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                List<String> v4 = new ArrayList<>();
                List<String> v6 = new ArrayList<>();
                for (InterfaceAddress ia : iface.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address) v4.add(a.getHostAddress() + "/" + ia.getNetworkPrefixLength());
                    else if (a instanceof Inet6Address) v6.add(a.getHostAddress().replaceFirst("%.*$", "") + "/" + ia.getNetworkPrefixLength());
                }
                String kind = NetworkInterfaceInfo.kindOf(iface.getName(), iface.isLoopback());
                boolean candidate = iface.isUp() && !iface.isLoopback() && !iface.isVirtual()
                        && (kind.equals("ETHERNET") || kind.equals("WIFI") || kind.equals("OTHER")) && v4.stream().anyMatch(a -> !a.startsWith("169.254."));
                out.add(new NetworkInterfaceInfo(iface.getName(), iface.getIndex(), iface.isUp(), iface.isLoopback(), iface.supportsMulticast(),
                        dev.shipyard.mdns.MdnsResponder.mac(iface), v4, v6, iface.getName().equals(defaultRoute), kind, candidate));
            }
        } catch (SocketException e) {
            log.warn("[NETWORK] Could not read network interfaces: {}", e.getMessage());
        }
        return out;
    }
}
