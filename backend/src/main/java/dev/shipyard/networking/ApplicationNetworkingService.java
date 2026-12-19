package dev.shipyard.networking;

import dev.shipyard.applications.Application;
import dev.shipyard.applications.ApplicationRepository;
import dev.shipyard.applications.ApplicationStatus;
import dev.shipyard.applications.ServiceConfig;
import dev.shipyard.applications.ServiceRepository;
import dev.shipyard.audit.AuditActions;
import dev.shipyard.audit.AuditService;
import dev.shipyard.common.BadRequestException;
import dev.shipyard.common.ConflictException;
import dev.shipyard.common.NotFoundException;
import dev.shipyard.deployments.Deployment;
import dev.shipyard.deployments.DeploymentRepository;
import dev.shipyard.dns.DnsRecord;
import dev.shipyard.dns.DnsRecordManager;
import dev.shipyard.domains.PublicUrls;
import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import dev.shipyard.proxy.ProxyRoute;
import dev.shipyard.proxy.ProxyRouteManager;
import dev.shipyard.proxy.ReverseProxyProvider;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Exposes applications on the LAN: hostname → DNS record → reverse-proxy route → validation →
 * reload → connectivity check. DNS and proxy are one operation: a failed proxy step removes the
 * DNS record it just created, and a failed DNS step never exposes the application through the
 * proxy. The application keeps running either way; its network state is then DEGRADED, never a
 * silent READY.
 *
 * <p>Deployment and application code only call {@link #expose} and {@link #release}.
 */
@Service
public class ApplicationNetworkingService {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(ApplicationNetworkingService.class);

    /**
     * An application's LAN exposure as the UI shows it.
     *
     * @param state READY, DEGRADED, PENDING (not deployed yet) or DISABLED
     * @param steps completed steps of the last exposure: DNS_CREATED, PROXY_CREATED, PROXY_VALIDATED, READY
     */
    public record Exposure(String applicationId, String hostname, boolean custom, boolean enabled, String generatedHostname, String state,
                           String detail, List<String> steps, String dnsStatus, String dnsDetail, String dnsAddress, String proxyStatus,
                           String proxyDetail, String internalAddress, String url, boolean tlsEnabled) {}

    private final ApplicationRepository applications;
    private final ServiceRepository services;
    private final DeploymentRepository deployments;
    private final ApplicationHostnameService hostnames;
    private final DnsRecordManager dns;
    private final ProxyRouteManager routes;
    private final NetworkInterfaceService interfaces;
    private final ServerIdentityService identity;
    private final NetworkSettingsService settings;
    private final PublicUrls publicUrls;
    private final EventBus events;
    private final AuditService audit;

    public ApplicationNetworkingService(ApplicationRepository applications, ServiceRepository services, DeploymentRepository deployments,
                                        ApplicationHostnameService hostnames, DnsRecordManager dns, ProxyRouteManager routes,
                                        NetworkInterfaceService interfaces, ServerIdentityService identity, NetworkSettingsService settings,
                                        PublicUrls publicUrls, EventBus events, AuditService audit) {
        this.applications = applications;
        this.services = services;
        this.deployments = deployments;
        this.hostnames = hostnames;
        this.dns = dns;
        this.routes = routes;
        this.interfaces = interfaces;
        this.identity = identity;
        this.settings = settings;
        this.publicUrls = publicUrls;
        this.events = events;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ deployment integration

    /** After a deployment or rollback became current. Never throws: networking problems never fail a deployment. */
    public Exposure expose(String applicationId, Consumer<String> out) {
        try {
            return doExpose(applicationId, out == null ? s -> { } : out, true);
        } catch (RuntimeException e) {
            log.warn("[NETWORK] Exposing {} failed", applicationId, e);
            hostnames.setState(applicationId, "DEGRADED", e.getMessage());
            if (out != null) out.accept("Local network: DEGRADED (" + e.getMessage() + ")");
            return view(applicationId);
        }
    }

    private Exposure doExpose(String applicationId, Consumer<String> out, boolean verify) {
        lock.lock();
        try {
            Application app = applications.get(applicationId);
            if (!settings.get().applicationHostnames()) {
                withdraw(app);
                hostnames.get(app.id()).ifPresent(h -> hostnames.setState(app.id(), "DISABLED", "Application hostnames are off"));
                return view(applicationId);
            }
            Deployment current = app.currentDeploymentId() == null ? null : deployments.findById(app.currentDeploymentId()).orElse(null);
            if (current == null) return view(applicationId);
            ApplicationHostname h = hostnames.ensure(app);
            if (!h.enabled()) {
                withdraw(app);
                hostnames.setState(app.id(), "DISABLED", null);
                return view(applicationId);
            }
            removeStale(app, h.hostname());
            List<String> steps = new ArrayList<>();

            // 1. DNS: never expose through the proxy without it.
            String address = interfaces.primaryAddress();
            DnsRecordManager.Outcome record = dns.ensure(new DnsRecordManager.Desired(h.hostname(), "A", address, app.id()));
            if (!record.ok()) {
                boolean removed = routes.remove(h.hostname());
                if (removed) routes.apply();
                return degraded(app, h, "DNS " + record.status().toLowerCase() + ": " + record.detail(), out);
            }
            steps.add("DNS_CREATED");

            // 2. Proxy route, validated and reloaded; on failure undo the route and the DNS record created above.
            String upstreamHost = current.isStatic() ? null : current.containerName();
            Integer upstreamPort = current.isStatic() ? null : current.internalPort() == null ? 8080 : current.internalPort();
            ProxyRouteManager.Change change;
            try {
                change = routes.put(h.hostname(), upstreamHost, upstreamPort, current.isStatic() ? "static" : "http", app.id(), false);
            } catch (IllegalStateException e) {
                if (record.created()) dns.remove(h.hostname(), "A");
                return degraded(app, h, "Reverse proxy: " + e.getMessage(), out);
            }
            steps.add("PROXY_CREATED");
            boolean needsApply = change.changed() || !"ACTIVE".equals(change.current().status());
            if (needsApply) {
                ReverseProxyProvider.Result applied = routes.apply();
                if (!applied.ok()) {
                    routes.restore(change);
                    routes.apply();
                    if (record.created()) dns.remove(h.hostname(), "A");
                    routes.route(h.hostname()).ifPresent(r -> routes.mark(r, "ERROR", applied.message()));
                    return degraded(app, h, "Reverse proxy: " + applied.message(), out);
                }
            }
            steps.add("PROXY_VALIDATED");
            ProxyRoute route = routes.route(h.hostname()).orElseThrow();
            routes.mark(route, "ACTIVE", null);
            if (needsApply) out.accept("Local network: " + h.hostname() + " → " + (route.upstream() == null ? "static site" : route.upstream())
                    + " (DNS " + record.status() + ", proxy route active)");

            // 3. Connectivity, through the proxy, for running applications.
            if (verify && app.status() == ApplicationStatus.RUNNING) {
                ReverseProxyProvider.Result test = routes.test(route);
                if (!test.ok()) return degraded(app, h, "Connectivity check failed: " + test.message(), out);
            }
            steps.add("READY");
            hostnames.setState(app.id(), "READY", null);
            out.accept("Local network: READY at " + publicUrls.url(h.hostname(), false));
            changed(app.id());
            return withSteps(view(applicationId), steps);
        } finally {
            lock.unlock();
        }
    }

    /** Before an application is deleted: route, then the DNS records Shipyard owns, then the hostname. */
    public void release(String applicationId) {
        lock.lock();
        try {
            try {
                Application app = applications.findById(applicationId).orElse(null);
                if (app != null) withdraw(app);
                else {
                    if (routes.removeForApplication(applicationId)) routes.apply();
                    dns.removeForApplication(applicationId);
                }
                hostnames.delete(applicationId);
            } catch (RuntimeException e) {
                // Leftovers are cleaned up by the reconciler (orphaned Shipyard records are deleted).
                log.warn("[NETWORK] Could not fully release {}: {}", applicationId, e.getMessage());
            }
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ user actions

    /**
     * Updates the upstream port for an application's active route and records the correction in the
     * service configuration and current deployment so reconciliation and future deployments retain it.
     * The provider is applied immediately; an already-running container is not restarted or changed.
     */
    @Transactional
    public ProxyRoute updateUpstreamPort(String routeId, Integer port) {
        if (port == null || port < 1 || port > 65535) throw new BadRequestException("Upstream port must be between 1 and 65535");
        lock.lock();
        try {
            ProxyRoute current = routes.routeById(routeId).orElseThrow(() -> new NotFoundException("Proxy route not found"));
            if (current.applicationId() == null || current.upstreamHost() == null || !"http".equals(current.protocol()) || !current.enabled()) {
                throw new BadRequestException("Only enabled application HTTP routes have an editable upstream port");
            }
            Application application = applications.get(current.applicationId());
            if (application.currentDeploymentId() == null) throw new ConflictException("Application has no active deployment");
            Deployment deployment = deployments.findById(application.currentDeploymentId())
                    .orElseThrow(() -> new ConflictException("Application has no active deployment"));
            if (deployment.isStatic() || !current.upstreamHost().equals(deployment.containerName())) {
                throw new ConflictException("Proxy route no longer matches the active deployment; refresh and try again");
            }
            ServiceConfig service = services.findByApplication(application.id()).stream().findFirst()
                    .orElseThrow(() -> new ConflictException("Application service configuration was not found"));

            ProxyRouteManager.Change change = routes.put(current.hostname(), current.upstreamHost(), port, current.protocol(),
                    current.applicationId(), current.tlsEnabled());
            try {
                // Caddy renders routes from the current deployment, so update it before applying the provider.
                // Service config is the explicit detector override used by future deployments.
                services.setInternalPort(service.id(), port);
                deployments.setInternalPort(deployment.id(), port);
                ReverseProxyProvider.Result applied = routes.apply();
                if (!applied.ok()) throw new IllegalStateException("Could not apply proxy route: " + applied.message());
                routes.mark(change.current(), "ACTIVE", null);
                if (application.status() == ApplicationStatus.RUNNING) test(application.id());
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("hostname", current.hostname());
                metadata.put("oldUpstreamPort", current.upstreamPort());
                metadata.put("upstreamPort", port);
                audit.record(AuditActions.APPLICATION_PROXY_ROUTE_CHANGED, "APPLICATION", application.id(), metadata);
                return routes.route(current.hostname()).orElse(change.current());
            } catch (RuntimeException failure) {
                try { routes.restore(change); } catch (RuntimeException restoreFailure) { failure.addSuppressed(restoreFailure); }
                try {
                    services.setInternalPort(service.id(), service.internalPort());
                    deployments.setInternalPort(deployment.id(), deployment.internalPort());
                } catch (RuntimeException restoreFailure) {
                    failure.addSuppressed(restoreFailure);
                }
                try {
                    ReverseProxyProvider.Result restored = routes.apply();
                    if (!restored.ok()) failure.addSuppressed(new IllegalStateException("Could not restore previous proxy route: " + restored.message()));
                } catch (RuntimeException restoreFailure) {
                    failure.addSuppressed(restoreFailure);
                }
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Sets or resets the hostname, or turns it on/off; re-exposes the application. */
    public Exposure updateHostname(String applicationId, String hostname, Boolean enabled) {
        Application app = applications.get(applicationId);
        ApplicationHostname before = hostnames.ensure(app);
        ApplicationHostname after;
        {
            lock.lock();
            try {
                after = hostnames.update(app, hostname, enabled);
            } finally {
                lock.unlock();
            }
        }
        if (!before.hostname().equals(after.hostname()) || before.enabled() != after.enabled()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("old", before.hostname());
            m.put("new", after.hostname());
            m.put("enabled", after.enabled());
            audit.record(AuditActions.APPLICATION_HOSTNAME_CHANGED, "APPLICATION", applicationId, m);
        }
        return expose(applicationId, null);
    }

    /** DNS resolution and an HTTP request through the proxy, without changing anything. */
    public Exposure test(String applicationId) {
        Exposure e = view(applicationId);
        if (e.hostname() == null || !e.enabled()) return e;
        List<String> problems = new ArrayList<>();
        String address = interfaces.primaryAddress();
        dns.invalidate();
        Optional<String> resolved = dns.resolve(e.hostname());
        if (dns.provider().authoritative() && settings.get().automaticDns()) {
            if (resolved.isEmpty()) problems.add("DNS: " + e.hostname() + " is not in " + dns.provider().displayName());
            else if (address != null && !resolved.get().equals(address)) problems.add("DNS: " + e.hostname() + " points to " + resolved.get() + ", not " + address);
        }
        Optional<ProxyRoute> route = routes.route(e.hostname());
        if (route.isEmpty()) problems.add("Reverse proxy: no route for " + e.hostname());
        else {
            ReverseProxyProvider.Result r = routes.test(route.get());
            if (!r.ok()) problems.add("Connectivity: " + r.message());
        }
        if (problems.isEmpty()) {
            if ("DEGRADED".equals(e.state())) hostnames.setState(applicationId, "READY", null);
            return view(applicationId);
        }
        hostnames.setState(applicationId, "DEGRADED", String.join("; ", problems));
        changed(applicationId);
        return view(applicationId);
    }

    // ------------------------------------------------------------------ reconciliation

    /**
     * Retries applications whose exposure is not READY or whose route no longer matches the current
     * deployment, then reconciles DNS and routes. Idempotent.
     */
    public void reconcileApplications() {
        lock.lock();
        try {
            for (Application app : applications.findAll()) {
                if (app.currentDeploymentId() == null) continue;
                Optional<ApplicationHostname> h = hostnames.get(app.id());
                boolean wanted = settings.get().applicationHostnames();
                if (h.isPresent() && !h.get().enabled()) continue;
                if (!wanted) {
                    if (h.isPresent() && !"DISABLED".equals(h.get().state())) doExpose(app.id(), s -> { }, false);
                    continue;
                }
                boolean retry = h.isEmpty() || "PENDING".equals(h.get().state()) || "DEGRADED".equals(h.get().state());
                if (!retry) {
                    Deployment d = deployments.findById(app.currentDeploymentId()).orElse(null);
                    Optional<ProxyRoute> route = routes.route(h.get().hostname());
                    String upstream = d == null || d.isStatic() ? null : d.containerName();
                    retry = route.isEmpty() || !Objects.equals(route.get().upstreamHost(), upstream) || !"ACTIVE".equals(route.get().status());
                }
                if (retry) {
                    try {
                        doExpose(app.id(), s -> { }, true);
                    } catch (RuntimeException e) {
                        log.warn("[NETWORK] Reconciling {} failed: {}", app.slug(), e.getMessage());
                    }
                }
            }
        } finally {
            lock.unlock();
        }
    }

    public void reconcileProxy() {
        lock.lock();
        try {
            boolean platformChanged = routes.provider().setPlatformHostnames(platformHostnames());
            boolean changed = routes.reconcile();
            if (platformChanged && !changed) routes.apply();
        } finally {
            lock.unlock();
        }
    }

    /** DNS records Shipyard wants: the server, the management hostname, and every application with an active route. */
    public List<DnsRecordManager.Desired> desiredRecords() {
        String address = interfaces.primaryAddress();
        ServerIdentity id = identity.identity();
        List<DnsRecordManager.Desired> out = new ArrayList<>();
        out.add(new DnsRecordManager.Desired(id.fqdn(), "A", address, null));
        if (settings.get().managementHostname()) out.add(new DnsRecordManager.Desired(managementHostname(id), "A", address, null));
        if (settings.get().applicationHostnames()) {
            for (ApplicationHostname h : hostnames.all()) {
                if (!h.enabled()) continue;
                Optional<ProxyRoute> r = routes.route(h.hostname());
                if (r.isPresent() && r.get().enabled() && "ACTIVE".equals(r.get().status())) {
                    out.add(new DnsRecordManager.Desired(h.hostname(), "A", address, h.applicationId()));
                }
            }
        }
        return out;
    }

    public DnsRecordManager.ReconcileResult reconcileDns(boolean force) {
        lock.lock();
        try {
            return dns.reconcile(desiredRecords(), force);
        } finally {
            lock.unlock();
        }
    }

    public List<String> platformHostnames() {
        return settings.get().managementHostname() ? List.of(managementHostname(identity.identity())) : List.of();
    }

    public static String managementHostname(ServerIdentity id) {
        return Hostnames.MANAGEMENT_LABEL + "." + id.fqdn();
    }

    /** After the server hostname or domain changed: generated hostnames follow, then everything is re-exposed. */
    public void hostnamesChanged() {
        {
            lock.lock();
            try {
                hostnames.regenerate(applications.findAll());
            } finally {
                lock.unlock();
            }
        }
        reconcileApplications();
        reconcileProxy();
        reconcileDns(true);
    }

    // ------------------------------------------------------------------ views

    public Exposure view(String applicationId) {
        Application app = applications.get(applicationId);
        Optional<ApplicationHostname> h = hostnames.get(applicationId);
        String generated = hostnames.generate(app.slug());
        Deployment current = app.currentDeploymentId() == null ? null : deployments.findById(app.currentDeploymentId()).orElse(null);
        String internal = current == null ? null : current.isStatic() ? "static site" : current.containerName() + ":"
                + (current.internalPort() == null ? 8080 : current.internalPort());
        if (h.isEmpty()) {
            String state = !settings.get().applicationHostnames() ? "DISABLED" : "PENDING";
            String detail = state.equals("DISABLED") ? "Application hostnames are off" : "Assigned on the first deployment";
            return new Exposure(applicationId, null, false, settings.get().applicationHostnames(), generated, state, detail, List.of(), "NONE", null,
                    null, "NONE", null, internal, null, false);
        }
        ApplicationHostname x = h.get();
        Optional<DnsRecord> rec = dns.recordsFor(applicationId).stream().filter(r -> r.hostname().equals(x.hostname())).findFirst();
        String dnsStatus = !settings.get().automaticDns() ? "DISABLED" : rec.map(DnsRecord::status).orElse("NONE");
        if (rec.isPresent() && !rec.get().managedByShipyard() && "ACTIVE".equals(rec.get().status())) dnsStatus = "EXTERNAL";
        Optional<ProxyRoute> route = routes.route(x.hostname());
        String state = !settings.get().applicationHostnames() ? "DISABLED" : x.state();
        return new Exposure(applicationId, x.hostname(), x.custom(), x.enabled(), generated, state, x.detail(), List.of(), dnsStatus,
                rec.map(DnsRecord::detail).orElse(null), rec.map(DnsRecord::value).orElse(null), route.map(ProxyRoute::status).orElse("NONE"),
                route.map(ProxyRoute::detail).orElse(null), internal,
                route.isPresent() && x.enabled() ? publicUrls.url(x.hostname(), route.get().tlsEnabled()) : null,
                route.map(ProxyRoute::tlsEnabled).orElse(false));
    }

    // ------------------------------------------------------------------ internals

    private Exposure degraded(Application app, ApplicationHostname h, String detail, Consumer<String> out) {
        log.warn("[NETWORK] {} is DEGRADED: {}", h.hostname(), detail);
        hostnames.setState(app.id(), "DEGRADED", detail);
        out.accept("Local network: DEGRADED — " + detail + " (the application keeps running)");
        changed(app.id());
        return view(app.id());
    }

    /** Takes the application off the LAN: route first, then its DNS records. */
    private void withdraw(Application app) {
        if (routes.removeForApplication(app.id())) routes.apply();
        dns.removeForApplication(app.id());
    }

    /** Routes and records of an old hostname (after a rename). */
    private void removeStale(Application app, String hostname) {
        boolean removed = false;
        for (ProxyRoute r : routes.routesFor(app.id())) if (!r.hostname().equals(hostname)) removed |= routes.remove(r.hostname());
        if (removed) routes.apply();
        for (DnsRecord r : dns.recordsFor(app.id())) if (!r.hostname().equals(hostname)) dns.remove(r.hostname(), r.recordType());
    }

    private void changed(String applicationId) {
        events.publish(EventTypes.NETWORK_STATUS_CHANGED, applicationId, null, Map.of("applicationId", applicationId));
    }

    private static Exposure withSteps(Exposure e, List<String> steps) {
        return new Exposure(e.applicationId(), e.hostname(), e.custom(), e.enabled(), e.generatedHostname(), e.state(), e.detail(), List.copyOf(steps),
                e.dnsStatus(), e.dnsDetail(), e.dnsAddress(), e.proxyStatus(), e.proxyDetail(), e.internalAddress(), e.url(), e.tlsEnabled());
    }
}
