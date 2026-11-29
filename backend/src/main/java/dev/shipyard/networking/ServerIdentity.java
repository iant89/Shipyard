package dev.shipyard.networking;

import java.util.List;

/**
 * This server, independent of its address: the id never changes when the IP or
 * hostname does.
 *
 * @param hostname         effective hostname (configured, else the operating system's)
 * @param configured       true when the hostname was set in Shipyard rather than detected
 * @param osHostname       the operating system's hostname, as the network agent reports it
 * @param primaryAddress   LAN IPv4 address DNS records point to; null when unknown
 */
public record ServerIdentity(String id, String hostname, boolean configured, String osHostname, String mdnsHostname, String dnsDomain,
                             String fqdn, String primaryAddress, String lanInterface, List<String> detectedAddresses,
                             String createdAt, String updatedAt) {}
