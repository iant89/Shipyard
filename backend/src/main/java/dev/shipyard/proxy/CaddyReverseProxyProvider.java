package dev.shipyard.proxy;

import dev.shipyard.caddy.CaddyManager;
import dev.shipyard.config.PlatformProperties;
import dev.shipyard.networking.NetworkProperties;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Caddy as a {@link ReverseProxyProvider}. Routes are kept in {@link ProxyRouteTable} and
 * rendered into the owning application's site block by {@link CaddyManager}; {@link #reload()}
 * applies them through Caddy's admin API and {@link #validateConfiguration()} checks them with
 * {@code /adapt} first. TLS is the proxy's concern: a route with {@code tlsEnabled} gets a
 * certificate when the platform runs with HTTPS.
 */
@Component
public class CaddyReverseProxyProvider implements ReverseProxyProvider {
    private final CaddyManager caddy;
    private final ProxyRouteTable table;
    private final PlatformProperties props;
    private final NetworkProperties network;

    public CaddyReverseProxyProvider(CaddyManager caddy, ProxyRouteTable table, PlatformProperties props, NetworkProperties network) {
        this.caddy = caddy;
        this.table = table;
        this.props = props;
        this.network = network;
    }

    @Override
    public String name() {
        return "Caddy";
    }

    @Override
    public boolean managed() {
        return props.caddyAdminUrl() != null && !props.caddyAdminUrl().isBlank();
    }

    @Override
    public boolean setPlatformHostnames(List<String> hostnames) {
        if (caddy.platformHosts().equals(hostnames)) return false;
        caddy.setPlatformHosts(hostnames);
        return true;
    }

    @Override
    public ProxyRoute createRoute(ProxyRoute route) {
        table.put(route);
        return route;
    }

    @Override
    public ProxyRoute updateRoute(ProxyRoute route) {
        table.put(route);
        return route;
    }

    @Override
    public void deleteRoute(String hostname) {
        table.remove(hostname);
    }

    @Override
    public Optional<ProxyRoute> getRoute(String hostname) {
        return table.get(hostname);
    }

    @Override
    public List<ProxyRoute> listRoutes() {
        return table.all();
    }

    @Override
    public Result validateConfiguration() {
        CaddyManager.ReloadResult r = caddy.validate();
        return new Result(r.applied(), r.message());
    }

    @Override
    public Result reload() {
        CaddyManager.ReloadResult r = caddy.reload();
        // Without an admin API the Caddyfile is still written; Caddy picks it up on its next start.
        return new Result(r.applied() || !managed(), r.message());
    }

    /**
     * Requests {@code /} with the route's Host header from Caddy's HTTP listener. Any answer
     * below 500 means the route works (the application may redirect or ask for a login);
     * 502-504 mean Caddy has the route but cannot reach the application.
     */
    @Override
    public Result testRoute(ProxyRoute route) {
        return httpProbe(network.proxyTestUrl(), route.hostname());
    }

    static Result httpProbe(String proxyUrl, String hostname) {
        URI u = URI.create(proxyUrl);
        int port = u.getPort() > 0 ? u.getPort() : 80;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(u.getHost(), port), 3000);
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write(("GET / HTTP/1.1\r\nHost: " + hostname + "\r\nUser-Agent: Shipyard-route-test\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int c;
            while ((c = in.read()) != -1 && c != '\n' && head.size() < 256) head.write(c);
            String line = head.toString(StandardCharsets.US_ASCII).strip();
            String[] parts = line.split(" ");
            if (parts.length < 2 || !parts[0].startsWith("HTTP/")) return new Result(false, "Unexpected answer from the proxy: " + line);
            int status = Integer.parseInt(parts[1]);
            if (status >= 500) return new Result(false, "http://" + hostname + " answered HTTP " + status);
            return new Result(true, "http://" + hostname + " answered HTTP " + status);
        } catch (IOException | NumberFormatException e) {
            return new Result(false, "Could not reach the proxy at " + proxyUrl + ": " + e.getMessage());
        }
    }
}
