package dev.shipyard.networking;

import dev.shipyard.applications.Application;
import dev.shipyard.common.BadRequestException;
import dev.shipyard.common.ConflictException;
import dev.shipyard.common.Time;
import dev.shipyard.dns.DnsProvider;
import dev.shipyard.dns.DnsRecordManager;
import dev.shipyard.domains.DomainRepository;
import dev.shipyard.proxy.ProxyRoute;
import dev.shipyard.proxy.ProxyRouteManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Application LAN hostnames: {@code <slug>.<server>.<domain>} by default, or one the user
 * chose. Before a hostname is assigned it is checked against Shipyard's database (other
 * applications, domains, the server's own names), the DNS provider (records Shipyard does
 * not own) and the reverse proxy.
 */
@Service
public class ApplicationHostnameService {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private final ApplicationHostnameRepository repo;
    private final ServerIdentityService identity;
    private final NetworkSettingsService settings;
    private final DomainRepository domains;
    private final DnsRecordManager dns;
    private final ProxyRouteManager routes;

    public ApplicationHostnameService(ApplicationHostnameRepository repo, ServerIdentityService identity, NetworkSettingsService settings,
                                      DomainRepository domains, DnsRecordManager dns, ProxyRouteManager routes) {
        this.repo = repo;
        this.identity = identity;
        this.settings = settings;
        this.domains = domains;
        this.dns = dns;
        this.routes = routes;
    }

    public Optional<ApplicationHostname> get(String applicationId) {
        return repo.find(applicationId);
    }

    public List<ApplicationHostname> all() {
        return repo.findAll();
    }

    /** The generated hostname for a slug with the current server name and domain. */
    public String generate(String slug) {
        ServerIdentity id = identity.identity();
        return Hostnames.generate(slug, id.hostname(), id.dnsDomain());
    }

    /**
     * The application's hostname, assigning the generated one on first use. If that name is
     * taken, -2, -3, … is appended to the first label.
     */
    public ApplicationHostname ensure(Application app) {
        lock.lock();
        try {
            Optional<ApplicationHostname> existing = repo.find(app.id());
            if (existing.isPresent()) return existing.get();
            String base = generate(app.slug());
            String candidate = base;
            for (int i = 2; !conflicts(candidate, app.id()).isEmpty(); i++) {
                int dot = base.indexOf('.');
                candidate = base.substring(0, dot) + "-" + i + base.substring(dot);
                if (i > 50) throw new ConflictException("Could not find a free hostname for " + app.slug());
            }
            String now = Time.now();
            ApplicationHostname h = new ApplicationHostname(app.id(), candidate, false, true, "PENDING", null, now, now);
            repo.upsert(h);
            return h;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Sets a custom hostname ({@code hostname} non-blank), returns to the generated one ({@code ""}),
     * and/or turns the hostname on or off. Conflicts are refused, never overwritten.
     */
    public ApplicationHostname update(Application app, String hostname, Boolean enabled) {
        lock.lock();
        try {
            ApplicationHostname current = ensure(app);
            String next = current.hostname();
            boolean custom = current.custom();
            if (hostname != null) {
                if (hostname.isBlank()) {
                    next = generate(app.slug());
                    custom = false;
                } else {
                    next = Hostnames.applicationHostname(hostname);
                    custom = !next.equals(generate(app.slug()));
                }
                if (!next.equals(current.hostname())) {
                    List<String> c = conflicts(next, app.id());
                    if (!c.isEmpty()) throw new ConflictException(String.join("; ", c));
                }
            }
            boolean on = enabled == null ? current.enabled() : enabled;
            ApplicationHostname updated = new ApplicationHostname(app.id(), next, custom, on, on ? "PENDING" : "DISABLED", null, current.createdAt(), Time.now());
            repo.upsert(updated);
            return updated;
        } finally {
            lock.unlock();
        }
    }

    /** After the server hostname or DNS domain changed: generated hostnames follow it; custom ones are never touched. */
    public List<ApplicationHostname> regenerate(List<Application> apps) {
        lock.lock();
        try {
            List<ApplicationHostname> changed = new ArrayList<>();
            for (Application app : apps) {
                Optional<ApplicationHostname> h = repo.find(app.id());
                if (h.isEmpty() || h.get().custom()) continue;
                String next = generate(app.slug());
                if (next.equals(h.get().hostname()) || !conflicts(next, app.id()).isEmpty()) continue;
                ApplicationHostname updated = new ApplicationHostname(app.id(), next, false, h.get().enabled(), "PENDING", null, h.get().createdAt(), Time.now());
                repo.upsert(updated);
                changed.add(updated);
            }
            return changed;
        } finally {
            lock.unlock();
        }
    }

    public void setState(String applicationId, String state, String detail) {
        repo.setState(applicationId, state, detail, Time.now());
    }

    public void delete(String applicationId) {
        repo.delete(applicationId);
    }

    /** Everything a hostname would collide with; empty when it is free for {@code applicationId}. */
    public List<String> conflicts(String hostname, String applicationId) {
        List<String> out = new ArrayList<>();
        // 1. Shipyard's database: other applications' LAN hostnames and domains
        repo.findByHostname(hostname).filter(h -> !h.applicationId().equals(applicationId))
                .ifPresent(h -> out.add(hostname + " is already used by another application"));
        if (domains.hostnameExists(hostname)) {
            boolean own = domains.findAll().stream().anyMatch(d -> d.hostname().equals(hostname) && d.applicationId().equals(applicationId));
            if (!own) out.add(hostname + " is already a domain of another application");
        }
        // The server's own names
        ServerIdentity id = identity.identity();
        if (hostname.equals(id.fqdn())) out.add(hostname + " is this server's own name");
        if (hostname.equals(Hostnames.MANAGEMENT_LABEL + "." + id.fqdn())) out.add(hostname + " is Shipyard's management hostname");
        // 2. The DNS provider: a record Shipyard does not own
        if (settings.get().automaticDns()) {
            Optional<DnsProvider.Record> foreign = dns.foreignRecord(hostname);
            String address = id.primaryAddress();
            if (foreign.isPresent() && (address == null || !foreign.get().value().equals(address))) {
                out.add(hostname + " already exists in " + dns.provider().displayName() + " (points to " + foreign.get().value() + ")");
            }
        }
        // 3. The reverse proxy
        Optional<ProxyRoute> route = routes.route(hostname);
        if (route.isPresent() && !route.get().applicationId().equals(applicationId)) out.add(hostname + " is routed to another application");
        return out;
    }

    /** Validation without side effects, for the UI. */
    public List<String> check(Application app, String hostname) {
        String h;
        try {
            h = Hostnames.applicationHostname(hostname);
        } catch (BadRequestException e) {
            return List.of(e.getMessage());
        }
        return conflicts(h, app.id());
    }
}
