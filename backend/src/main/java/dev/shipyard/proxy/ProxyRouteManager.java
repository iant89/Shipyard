package dev.shipyard.proxy;

import dev.shipyard.common.Ids;
import dev.shipyard.common.Time;
import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import dev.shipyard.networking.ComponentHealth;
import dev.shipyard.networking.ComponentStatus;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Owns reverse-proxy routes for application LAN hostnames. The database holds the desired
 * routes; the {@link ReverseProxyProvider} holds what the proxy serves. Every change can be
 * undone with {@link #restore(Change)}, which deployment rollback relies on.
 */
@Service
public class ProxyRouteManager {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(ProxyRouteManager.class);

    /** One applied change: what the route was before (null = did not exist) and what it is now. */
    public record Change(ProxyRoute previous, ProxyRoute current, boolean changed) {}

    private final ProxyRouteRepository repo;
    private final ReverseProxyProvider provider;
    private final EventBus events;
    private volatile ComponentStatus status = ComponentStatus.of(ComponentHealth.DEGRADED, "Not checked yet");

    public ProxyRouteManager(ProxyRouteRepository repo, ReverseProxyProvider provider, EventBus events) {
        this.repo = repo;
        this.provider = provider;
        this.events = events;
    }

    public List<ProxyRoute> routes() {
        return repo.findAll();
    }

    public List<ProxyRoute> routesFor(String applicationId) {
        return repo.findByApplication(applicationId);
    }

    public Optional<ProxyRoute> routeById(String id) {
        return repo.findById(id);
    }

    public Optional<ProxyRoute> route(String hostname) {
        return repo.findByHostname(hostname.toLowerCase(Locale.ROOT));
    }

    public ReverseProxyProvider provider() {
        return provider;
    }

    public ComponentStatus status() {
        if (!provider.managed()) {
            return ComponentStatus.of(ComponentHealth.DEGRADED, provider.name() + " admin API not configured: routes are written but not applied live");
        }
        return status;
    }

    /**
     * Saves {@code desired} (matched by hostname) and hands it to the provider. Not live until
     * {@link #apply()}. Unchanged routes are left alone.
     */
    public Change put(String hostname, String upstreamHost, Integer upstreamPort, String protocol, String applicationId,
                                   boolean tls) {
        lock.lock();
        try {
            String h = hostname.toLowerCase(Locale.ROOT);
            ProxyRoute previous = repo.findByHostname(h).orElse(null);
            // A hostname changing hands between applications is a conflict the caller must resolve first.
            if (previous != null && !previous.applicationId().equals(applicationId)) {
                throw new IllegalStateException(h + " is routed to another application");
            }
            String now = Time.now();
            ProxyRoute desired = new ProxyRoute(previous == null ? Ids.uuid() : previous.id(), h, upstreamHost, upstreamPort, protocol, applicationId,
                    null, true, tls, previous == null ? "PENDING" : previous.status(), previous == null ? null : previous.detail(),
                    previous == null ? now : previous.createdAt(), now);
            boolean inProvider = provider.getRoute(h).map(r -> r.sameTarget(desired)).orElse(false);
            if (desired.sameTarget(previous) && inProvider) return new Change(previous, previous, false);
            if (previous == null) repo.insert(desired);
            else repo.update(desired);
            if (provider.getRoute(h).isPresent()) provider.updateRoute(desired);
            else provider.createRoute(desired);
            publish(previous == null ? EventTypes.PROXY_ROUTE_CREATED : EventTypes.PROXY_ROUTE_UPDATED, desired);
            if (previous == null) log.info("[PROXY] Route created: hostname={} upstream={}", h, desired.upstream() == null ? "static" : desired.upstream());
            else log.info("[PROXY] Route updated: hostname={} upstream={}", h, desired.upstream() == null ? "static" : desired.upstream());
            return new Change(previous, desired, true);
        } finally {
            lock.unlock();
        }
    }

    /** Undoes a {@link #put}: the previous route comes back, or the new one goes away. Call {@link #apply()} afterwards. */
    public void restore(Change change) {
        lock.lock();
        try {
            if (!change.changed()) return;
            if (change.previous() == null) {
                repo.delete(change.current().id());
                provider.deleteRoute(change.current().hostname());
                publish(EventTypes.PROXY_ROUTE_DELETED, change.current());
                log.info("[PROXY] Route rolled back (removed): hostname={}", change.current().hostname());
            } else {
                repo.update(change.previous());
                if (change.previous().enabled() && "ACTIVE".equals(change.previous().status())) provider.updateRoute(change.previous());
                else provider.deleteRoute(change.previous().hostname());
                publish(EventTypes.PROXY_ROUTE_UPDATED, change.previous());
                log.info("[PROXY] Route rolled back: hostname={}", change.previous().hostname());
            }
        } finally {
            lock.unlock();
        }
    }

    public void mark(ProxyRoute route, String status, String detail) {
        lock.lock();
        try {
            repo.findByHostname(route.hostname()).ifPresent(r -> {
                ProxyRoute updated = r.withStatus(status, detail, Time.now());
                repo.update(updated);
                if ("ACTIVE".equals(status) && updated.enabled()) provider.updateRoute(updated);
            });
        } finally {
            lock.unlock();
        }
    }

    /** Validates the configuration, then applies it. */
    public ReverseProxyProvider.Result apply() {
        lock.lock();
        try {
            ReverseProxyProvider.Result v;
            try {
                v = provider.validateConfiguration();
            } catch (RuntimeException e) {
                v = new ReverseProxyProvider.Result(false, e.getMessage());
            }
            if (!v.ok()) {
                status = ComponentStatus.of(ComponentHealth.UNAVAILABLE, v.message());
                log.warn("[PROXY] Configuration invalid: {}", v.message());
                return v;
            }
            ReverseProxyProvider.Result r;
            try {
                r = provider.reload();
            } catch (RuntimeException e) {
                r = new ReverseProxyProvider.Result(false, e.getMessage());
            }
            status = ComponentStatus.of(r.ok() ? ComponentHealth.HEALTHY : ComponentHealth.UNAVAILABLE, r.message());
            if (r.ok()) {
                events.publish(EventTypes.PROXY_CONFIGURATION_RELOADED, null, null, Map.of("provider", provider.name(), "message", r.message()));
            } else {
                log.warn("[PROXY] Reload failed: {}", r.message());
            }
            return r;
        } finally {
            lock.unlock();
        }
    }

    public ReverseProxyProvider.Result test(ProxyRoute route) {
        try {
            return provider.testRoute(route);
        } catch (RuntimeException e) {
            return new ReverseProxyProvider.Result(false, e.getMessage());
        }
    }

    /** Removes a route (and makes it live). */
    public boolean remove(String hostname) {
        lock.lock();
        try {
            Optional<ProxyRoute> r = repo.findByHostname(hostname.toLowerCase(Locale.ROOT));
            if (r.isEmpty()) return false;
            repo.delete(r.get().id());
            provider.deleteRoute(r.get().hostname());
            publish(EventTypes.PROXY_ROUTE_DELETED, r.get());
            log.info("[PROXY] Route removed: hostname={}", r.get().hostname());
            return true;
        } finally {
            lock.unlock();
        }
    }

    public boolean removeForApplication(String applicationId) {
        lock.lock();
        try {
            boolean any = false;
            for (ProxyRoute r : repo.findByApplication(applicationId)) any |= remove(r.hostname());
            return any;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Makes the provider serve exactly the active, enabled database routes. Returns true when
     * something had to change (and was applied). Running it again changes nothing.
     */
    public boolean reconcile() {
        lock.lock();
        try {
            List<ProxyRoute> desired = repo.findAll().stream().filter(r -> r.enabled() && "ACTIVE".equals(r.status())).toList();
            Set<String> wanted = desired.stream().map(ProxyRoute::hostname).collect(Collectors.toSet());
            boolean changed = false;
            for (ProxyRoute r : desired) {
                Optional<ProxyRoute> live = provider.getRoute(r.hostname());
                if (live.isEmpty()) { provider.createRoute(r); changed = true; }
                else if (!live.get().sameTarget(r)) { provider.updateRoute(r); changed = true; }
            }
            for (ProxyRoute live : provider.listRoutes()) {
                if (!wanted.contains(live.hostname())) { provider.deleteRoute(live.hostname()); changed = true; }
            }
            if (changed) {
                log.info("[PROXY] Reconciled routes with {}", provider.name());
                apply();
            }
            return changed;
        } finally {
            lock.unlock();
        }
    }

    private void publish(String type, ProxyRoute r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hostname", r.hostname());
        m.put("upstream", r.upstream());
        m.put("protocol", r.protocol());
        events.publish(type, r.applicationId(), null, m);
    }
}
