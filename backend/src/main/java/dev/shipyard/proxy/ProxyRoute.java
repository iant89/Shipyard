package dev.shipyard.proxy;

/**
 * A reverse-proxy route: hostname → upstream. Upstreams are Docker container names on the
 * shipyard network (never container IPs, which change); static sites have no upstream host
 * and protocol {@code static}.
 *
 * @param status PENDING, ACTIVE, ERROR, DISABLED
 */
public record ProxyRoute(String id, String hostname, String upstreamHost, Integer upstreamPort, String protocol, String applicationId,
                         String serverId, boolean enabled, boolean tlsEnabled, String status, String detail, String createdAt, String updatedAt) {

    public String upstream() {
        return upstreamHost == null ? null : upstreamHost + (upstreamPort == null ? "" : ":" + upstreamPort);
    }

    /** Same target and settings (ignores id, status and timestamps). */
    public boolean sameTarget(ProxyRoute o) {
        return o != null && hostname.equals(o.hostname) && java.util.Objects.equals(upstreamHost, o.upstreamHost)
                && java.util.Objects.equals(upstreamPort, o.upstreamPort) && protocol.equals(o.protocol)
                && java.util.Objects.equals(applicationId, o.applicationId) && enabled == o.enabled && tlsEnabled == o.tlsEnabled;
    }

    public ProxyRoute withStatus(String status, String detail, String updatedAt) {
        return new ProxyRoute(id, hostname, upstreamHost, upstreamPort, protocol, applicationId, serverId, enabled, tlsEnabled, status, detail,
                createdAt, updatedAt);
    }
}
