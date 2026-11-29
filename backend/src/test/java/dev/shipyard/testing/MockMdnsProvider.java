package dev.shipyard.testing;

import dev.shipyard.networking.MdnsProvider;
import dev.shipyard.networking.NetworkInterfaceInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** mDNS provider for tests: a configurable host view, the last advertisement and settable browse results. */
public class MockMdnsProvider implements MdnsProvider {
    public volatile boolean running = true;
    public volatile String osHostname = "saturn";
    public volatile String hostnameState = "PUBLISHED";
    public volatile List<NetworkInterfaceInfo> interfaces = new ArrayList<>(List.of(
            iface("lo", 1, "127.0.0.1/8", false, "LOOPBACK"),
            iface("enp3s0", 2, "10.251.2.10/24", true, "ETHERNET"),
            iface("docker0", 3, "172.17.0.1/16", false, "DOCKER")));
    public volatile Advertisement last;
    public final AtomicInteger applies = new AtomicInteger();
    public final AtomicInteger reannounces = new AtomicInteger();
    public final List<ServiceInstance> seen = new CopyOnWriteArrayList<>();

    public static NetworkInterfaceInfo iface(String name, int index, String ipv4, boolean defaultRoute, String kind) {
        boolean loopback = kind.equals("LOOPBACK");
        boolean candidate = !loopback && (kind.equals("ETHERNET") || kind.equals("WIFI") || kind.equals("OTHER"));
        return new NetworkInterfaceInfo(name, index, true, loopback, true, loopback ? null : "02:00:00:00:00:0" + index,
                ipv4 == null ? List.of() : List.of(ipv4), List.of(), defaultRoute, kind, candidate && ipv4 != null);
    }

    /** Moves enp3s0 to a new address (an IP change). */
    public void setAddress(String name, String ipv4) {
        List<NetworkInterfaceInfo> next = new ArrayList<>();
        for (NetworkInterfaceInfo i : interfaces) {
            next.add(i.name().equals(name) ? iface(name, i.index(), ipv4, i.defaultRoute(), i.kind()) : i);
        }
        interfaces = next;
    }

    @Override public String name() { return "Mock mDNS"; }

    @Override
    public Status status() {
        return new Status(running, running ? "Running" : "Not running", osHostname, last == null ? null : last.hostname() + ".local", hostnameState, 0,
                last == null ? List.of() : last.services().stream().map(s -> s.instance() + "." + s.type() + ".local").toList(),
                running ? interfaces : List.of(), "enp3s0", List.of());
    }

    @Override
    public void apply(Advertisement advertisement) {
        if (!advertisement.equals(last)) applies.incrementAndGet();
        last = advertisement;
    }

    @Override
    public List<ServiceInstance> browseResults() {
        return new ArrayList<>(seen);
    }

    @Override
    public void reannounce() {
        reannounces.incrementAndGet();
    }
}
