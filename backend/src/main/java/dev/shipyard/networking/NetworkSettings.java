package dev.shipyard.networking;

/**
 * Global networking settings (Settings → Networking). The server hostname lives in
 * {@link ServerIdentity}. Secrets (the Pi-hole password) are never part of this record.
 */
public record NetworkSettings(
        String dnsDomain,
        /** Preferred LAN interface; null = automatic (the default-route interface). */
        String lanInterface,
        /** Fixed LAN address; null = the selected interface's IPv4 address. */
        String lanAddress,
        /** manual | pihole | dnsmasq */
        String dnsProvider,
        String piholeUrl,
        boolean piholePasswordSet,
        String dnsmasqHostsFile,
        /** Create and update DNS records for application hostnames automatically. */
        boolean automaticDns,
        /** Publish the server name and the Shipyard service with mDNS. */
        boolean automaticMdns,
        /** Browse the LAN for other Shipyard servers. */
        boolean automaticDiscovery,
        /** Give every application a LAN hostname (<slug>.<server>.<domain>). */
        boolean applicationHostnames,
        /** Serve the Shipyard UI at shipyard.<server>.<domain>. */
        boolean managementHostname,
        int discoveryOfflineSeconds) {

    public static final String MANUAL = "manual";
    public static final String PIHOLE = "pihole";
    public static final String DNSMASQ = "dnsmasq";
}
