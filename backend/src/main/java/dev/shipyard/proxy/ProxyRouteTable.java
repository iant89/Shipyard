package dev.shipyard.proxy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * The routes the Caddy configuration is rendered with (the Caddy provider's actual state).
 * Loaded from the database on first use, so a restart serves the same routes before the
 * reconciler has run.
 */
@Component
public class ProxyRouteTable {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private final ProxyRouteRepository repo;
    private final Map<String, ProxyRoute> routes = new ConcurrentHashMap<>();
    private volatile boolean loaded;

    public ProxyRouteTable(@Lazy ProxyRouteRepository repo) {
        this.repo = repo;
    }

    private void load() {
        if (loaded) return;
        {
            lock.lock();
            try {
                if (loaded) return;
                try {
                    for (ProxyRoute r : repo.findAll()) if (r.enabled() && "ACTIVE".equals(r.status())) routes.put(r.hostname(), r);
                } catch (RuntimeException ignored) {
                    // database not ready yet (tests with mocks): start empty
                }
                loaded = true;
            } finally {
                lock.unlock();
            }
        }
    }

    public void put(ProxyRoute r) {
        load();
        routes.put(r.hostname().toLowerCase(Locale.ROOT), r);
    }

    public void remove(String hostname) {
        load();
        routes.remove(hostname.toLowerCase(Locale.ROOT));
    }

    public Optional<ProxyRoute> get(String hostname) {
        load();
        return Optional.ofNullable(routes.get(hostname.toLowerCase(Locale.ROOT)));
    }

    public List<ProxyRoute> all() {
        load();
        return new ArrayList<>(routes.values());
    }

    /** Enabled routes of one application, for its Caddy site block. */
    public List<ProxyRoute> forApplication(String applicationId) {
        load();
        return routes.values().stream().filter(r -> r.enabled() && applicationId.equals(r.applicationId())).toList();
    }
}
