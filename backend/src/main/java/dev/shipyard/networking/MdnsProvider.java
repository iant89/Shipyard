package dev.shipyard.networking;

import java.util.List;
import java.util.Map;

/**
 * The mDNS / DNS-SD implementation Shipyard drives. Shipyard never speaks the mDNS
 * protocol from its own (bridged) container: the provider does, on the host network.
 * The production provider is the network agent ({@code dev.shipyard.mdns.AgentMdnsProvider});
 * tests use a mock.
 */
public interface MdnsProvider {

    /** What to publish. {@code enabled=false} withdraws the hostname and services. */
    record Advertisement(boolean enabled, String hostname, List<String> interfaces, List<ServiceAdvertisement> services,
                         List<String> browseTypes, String serverId) {}

    /** A DNS-SD service, e.g. instance "Shipyard on saturn", type "_shipyard._tcp". */
    record ServiceAdvertisement(String instance, String type, int port, Map<String, String> txt) {}

    /** A service instance seen on the network. {@code goodbye} = it withdrew itself (TTL 0). */
    record ServiceInstance(String name, String instance, String type, String host, int port, Map<String, String> txt,
                           List<String> addresses, long lastSeenEpochSeconds, boolean goodbye) {}

    /**
     * The provider's view of the host.
     *
     * @param running         heartbeat is fresh
     * @param hostnameState   PROBING, PUBLISHED, SYSTEM (another responder on the host, e.g. Avahi, owns it), CONFLICT or DISABLED
     * @param otherResponders other processes bound to UDP 5353 on the host (avahi-daemon, systemd-resolved, …)
     * @param interfaces      every host interface, or empty when the provider cannot see them
     */
    record Status(boolean running, String detail, String osHostname, String hostname, String hostnameState, int otherResponders,
                  List<String> services, List<NetworkInterfaceInfo> interfaces, String defaultRoute, List<String> addresses) {}

    String name();

    Status status();

    /** Applies the advertisement; idempotent (nothing changes when it equals the last one). */
    void apply(Advertisement advertisement);

    /** Service instances seen on the network, including this server's own. */
    List<ServiceInstance> browseResults();

    /** Asks the provider to browse now instead of at its next interval. */
    default void requestBrowse() {}

    /** Asks the provider to announce everything again (after an address change, so caches update at once). */
    default void reannounce() {}
}
