package dev.shipyard.proxy;

import java.util.List;
import java.util.Optional;

/**
 * The reverse proxy that routes application hostnames (Caddy today; Traefik or Nginx could
 * implement this too). Route changes take effect on {@link #reload()}. Code outside the proxy
 * package uses {@link ProxyRouteManager}, never a provider directly.
 */
public interface ReverseProxyProvider {

    record Result(boolean ok, String message) {}

    String name();

    ProxyRoute createRoute(ProxyRoute route);

    ProxyRoute updateRoute(ProxyRoute route);

    void deleteRoute(String hostname);

    Optional<ProxyRoute> getRoute(String hostname);

    List<ProxyRoute> listRoutes();

    /** Checks the configuration the current routes produce, without applying it. */
    Result validateConfiguration();

    /** Applies the current routes. */
    Result reload();

    /** Sends a request for the route's hostname through the proxy. */
    Result testRoute(ProxyRoute route);

    /** LAN hostnames that route to the Shipyard UI itself (the management hostname). Returns true when they changed. */
    default boolean setPlatformHostnames(List<String> hostnames) {
        return false;
    }

    /** Whether the proxy can be managed at all (its admin API is configured). */
    default boolean managed() {
        return true;
    }
}
