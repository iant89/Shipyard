package dev.shipyard.networking;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Defaults for the networking settings, bound from {@code shipyard.network.*}
 * (SHIPYARD_* environment variables, see application.yml). Values saved in
 * Settings → Networking take precedence over these.
 */
@ConfigurationProperties(prefix = "shipyard.network")
public record NetworkProperties(
        /** Server hostname; blank = the operating system's hostname. */
        String hostname,
        /** Local DNS domain for application hostnames (default home.arpa). */
        String dnsDomain,
        /** Preferred LAN interface (e.g. enp3s0); blank = the default-route interface. */
        String lanInterface,
        /** Fixed LAN address for DNS records; blank = detected from the LAN interface. */
        String lanAddress,
        /** DNS provider: manual, pihole or dnsmasq. */
        String dnsProvider,
        String piholeUrl,
        /** Pi-hole web password / app password (v6) or API token (v5). Never logged. */
        String piholePassword,
        /** Hosts file managed for dnsmasq (default {dataDir}/dns/shipyard.hosts). */
        String dnsmasqHostsFile,
        /** Seconds without an mDNS answer before a discovered server is OFFLINE. */
        Integer discoveryOfflineSeconds,
        /** Port and protocol advertised in _shipyard._tcp (default derived from the public URL). */
        Integer advertisedPort,
        String advertisedProtocol,
        /** Background reconciliation intervals in seconds (0 disables that loop). */
        Integer addressCheckSeconds,
        Integer dnsCheckSeconds,
        Integer proxyCheckSeconds,
        /** URL Shipyard reaches Caddy's HTTP listener at, for route connectivity tests. */
        String proxyTestUrl
) {
    public NetworkProperties {
        if (dnsDomain == null || dnsDomain.isBlank()) dnsDomain = "home.arpa";
        if (dnsProvider == null || dnsProvider.isBlank()) dnsProvider = "manual";
        if (discoveryOfflineSeconds == null || discoveryOfflineSeconds <= 0) discoveryOfflineSeconds = 120;
        if (addressCheckSeconds == null || addressCheckSeconds < 0) addressCheckSeconds = 30;
        if (dnsCheckSeconds == null || dnsCheckSeconds < 0) dnsCheckSeconds = 60;
        if (proxyCheckSeconds == null || proxyCheckSeconds < 0) proxyCheckSeconds = 30;
        if (proxyTestUrl == null || proxyTestUrl.isBlank()) proxyTestUrl = "http://caddy:80";
    }

    public static NetworkProperties defaults() {
        return new NetworkProperties(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }
}
