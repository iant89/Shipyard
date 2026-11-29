package dev.shipyard.testing;

import dev.shipyard.proxy.ProxyRoute;
import dev.shipyard.proxy.ReverseProxyProvider;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reverse proxy for tests. Routes become live on {@link #reload()}. With {@link #forward} on,
 * {@link #testRoute} really sends an HTTP request to the route's upstream, so an end-to-end
 * test can check the application answers through its hostname.
 */
public class MockReverseProxyProvider implements ReverseProxyProvider {
    private final Map<String, ProxyRoute> pending = new ConcurrentHashMap<>();
    public final Map<String, ProxyRoute> live = new ConcurrentHashMap<>();
    public final AtomicInteger reloads = new AtomicInteger();
    public volatile boolean failValidation;
    public volatile boolean failReload;
    public volatile boolean failTest;
    public volatile boolean forward;
    public volatile List<String> platformHostnames = List.of();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).proxy(java.net.ProxySelector.of(null)).build();

    @Override public String name() { return "Mock proxy"; }

    @Override public ProxyRoute createRoute(ProxyRoute route) { pending.put(route.hostname(), route); return route; }
    @Override public ProxyRoute updateRoute(ProxyRoute route) { pending.put(route.hostname(), route); return route; }
    @Override public void deleteRoute(String hostname) { pending.remove(hostname); }
    @Override public Optional<ProxyRoute> getRoute(String hostname) { return Optional.ofNullable(pending.get(hostname)); }
    @Override public List<ProxyRoute> listRoutes() { return new ArrayList<>(pending.values()); }

    @Override
    public boolean setPlatformHostnames(List<String> hostnames) {
        if (platformHostnames.equals(hostnames)) return false;
        platformHostnames = List.copyOf(hostnames);
        return true;
    }

    @Override
    public Result validateConfiguration() {
        return failValidation ? new Result(false, "Mock proxy: invalid configuration") : new Result(true, "valid");
    }

    @Override
    public Result reload() {
        if (failReload) return new Result(false, "Mock proxy: reload failed");
        reloads.incrementAndGet();
        live.clear();
        live.putAll(pending);
        return new Result(true, "reloaded");
    }

    @Override
    public Result testRoute(ProxyRoute route) {
        if (failTest) return new Result(false, "Mock proxy: upstream unreachable");
        ProxyRoute r = live.get(route.hostname());
        if (r == null) return new Result(false, "No live route for " + route.hostname());
        if (!forward || r.upstreamHost() == null) return new Result(true, "HTTP 200 (simulated)");
        return get(r).map(status -> new Result(status < 500, "HTTP " + status)).orElse(new Result(false, "upstream unreachable"));
    }

    /** Performs the request a browser would make to http://hostname/ through this proxy. */
    public Optional<Integer> request(String hostname) {
        ProxyRoute r = live.get(hostname);
        return r == null ? Optional.empty() : get(r);
    }

    public Optional<String> body(String hostname) {
        ProxyRoute r = live.get(hostname);
        if (r == null) return Optional.empty();
        try {
            return Optional.of(http.send(HttpRequest.newBuilder(URI.create("http://" + r.upstream() + "/")).timeout(Duration.ofSeconds(3)).build(),
                    HttpResponse.BodyHandlers.ofString()).body());
        } catch (IOException | InterruptedException e) {
            return Optional.empty();
        }
    }

    private Optional<Integer> get(ProxyRoute r) {
        try {
            return Optional.of(http.send(HttpRequest.newBuilder(URI.create("http://" + r.upstream() + "/")).timeout(Duration.ofSeconds(3)).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
        } catch (IOException | InterruptedException e) {
            return Optional.empty();
        }
    }
}
