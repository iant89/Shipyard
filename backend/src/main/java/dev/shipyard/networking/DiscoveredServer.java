package dev.shipyard.networking;

import java.util.List;

/**
 * Another Shipyard server seen with mDNS. Discovery is only a hint: it never authenticates
 * a server, and Shipyard never runs anything on a server because it was discovered.
 *
 * @param status ONLINE, OFFLINE or UNKNOWN (the mDNS agent is not running, so Shipyard cannot tell)
 */
public record DiscoveredServer(String serverId, String name, String hostname, String mdnsHostname, List<String> ipAddresses, int port,
                               String version, String protocol, String api, String fqdn, List<String> services, String url,
                               String firstSeen, String lastSeen, String status) {}
