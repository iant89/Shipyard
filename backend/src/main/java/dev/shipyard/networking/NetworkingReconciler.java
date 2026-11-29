package dev.shipyard.networking;

import dev.shipyard.audit.AuditActions;
import dev.shipyard.audit.AuditService;
import dev.shipyard.dns.DnsRecordManager;
import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import dev.shipyard.proxy.ProxyRoute;
import dev.shipyard.proxy.ProxyRouteManager;
import dev.shipyard.proxy.ReverseProxyProvider;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Keeps the network matching Shipyard's desired state: on startup, on a schedule
 * (address every 30 s, DNS every 60 s, proxy every 30 s by default) and when the LAN
 * address changes. Every step is idempotent: running it again changes nothing, and
 * nothing is recreated when it already matches. A failing component is reported as
 * DEGRADED or UNAVAILABLE and never stops Shipyard.
 */
@Service
public class NetworkingReconciler {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(NetworkingReconciler.class);

    /** Everything the Networking settings page shows at a glance. */
    public record NetworkStatus(ServerIdentity identity, NetworkSettings settings, Map<String, ComponentStatus> components,
                                NetworkInterfaceService.Snapshot interfaces, MdnsService.View mdns, String dnsProvider, String dnsProviderName,
                                boolean dnsAuthoritative, long managedRecords, String proxyProvider, int proxyRoutes, int discoveredServers,
                                String managementHostname, String lastReconciledAt, List<String> lastReconcileErrors) {}

    private final NetworkInterfaceService interfaces;
    private final ServerIdentityService identity;
    private final MdnsService mdns;
    private final ServiceDiscoveryService discovery;
    private final DnsRecordManager dns;
    private final ProxyRouteManager routes;
    private final ApplicationNetworkingService applications;
    private final NetworkSettingsService settings;
    private final NetworkProperties props;
    private final EventBus events;
    private final AuditService audit;
    private volatile ScheduledExecutorService scheduler;
    private volatile String lastReconciledAt;
    private volatile List<String> lastErrors = List.of();
    private volatile Map<String, ComponentStatus> startup = new LinkedHashMap<>();

    public NetworkingReconciler(NetworkInterfaceService interfaces, ServerIdentityService identity, MdnsService mdns,
                                ServiceDiscoveryService discovery, DnsRecordManager dns, ProxyRouteManager routes,
                                ApplicationNetworkingService applications, NetworkSettingsService settings, NetworkProperties props,
                                EventBus events, AuditService audit) {
        this.interfaces = interfaces;
        this.identity = identity;
        this.mdns = mdns;
        this.discovery = discovery;
        this.dns = dns;
        this.routes = routes;
        this.applications = applications;
        this.settings = settings;
        this.props = props;
        this.events = events;
        this.audit = audit;
        interfaces.addListener(this::onAddressChange);
    }

    // ------------------------------------------------------------------ startup

    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        Thread.ofPlatform().daemon().name("networking-startup").start(() -> {
            startupReconciliation();
            startMonitoring();
        });
    }

    /**
     * Spec order: configuration and server id, interfaces and LAN interface, mDNS, DNS provider,
     * proxy, managed applications, DNS records, proxy routes. Each step may fail on its own.
     */
    public Map<String, ComponentStatus> startupReconciliation() {
        lock.lock();
        try {
            Map<String, ComponentStatus> r = new LinkedHashMap<>();
            List<String> errors = new ArrayList<>();
            step(r, errors, "identity", () -> {
                ServerIdentity id = identity.identity();
                log.info("[NETWORK] Server identity: serverId={} hostname={} fqdn={}", id.id(), id.hostname(), id.fqdn());
                return ComponentStatus.of(ComponentHealth.HEALTHY, id.fqdn());
            });
            step(r, errors, "interfaces", () -> {
                interfaces.monitorChanges();
                NetworkInterfaceService.Snapshot s = interfaces.current();
                log.info("[NETWORK] LAN interface: {} address={} (source {})", s.preferred() == null ? "none" : s.preferred().name(),
                        s.primaryAddress(), s.source());
                return interfaceStatus(s);
            });
            step(r, errors, "mdns", () -> {
                mdns.apply();
                return mdns.view().status();
            });
            step(r, errors, "dns", () -> {
                dns.testConnection();
                return dns.status();
            });
            step(r, errors, "applications", () -> {
                applications.reconcileApplications();
                return ComponentStatus.of(ComponentHealth.HEALTHY, "Application hostnames reconciled");
            });
            step(r, errors, "dnsRecords", () -> {
                applications.reconcileDns(true);
                return dns.status();
            });
            step(r, errors, "proxy", () -> {
                applications.reconcileProxy();
                return routes.status();
            });
            startup = r;
            lastErrors = List.copyOf(errors);
            lastReconciledAt = dev.shipyard.common.Time.now();
            events.publish(EventTypes.NETWORK_STATUS_CHANGED, null, null, Map.of("reason", "startup"));
            return r;
        } finally {
            lock.unlock();
        }
    }

    private void startMonitoring() {
        if (scheduler != null) return;
        ScheduledExecutorService s = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("networking-reconciler").factory());
        schedule(s, props.addressCheckSeconds(), this::tickAddress);
        schedule(s, props.dnsCheckSeconds(), this::tickDns);
        schedule(s, props.proxyCheckSeconds(), this::tickProxy);
        scheduler = s;
    }

    private static void schedule(ScheduledExecutorService s, int seconds, Runnable task) {
        if (seconds <= 0) return;
        s.scheduleWithFixedDelay(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.warn("[NETWORK] Background reconciliation failed: {}", e.getMessage());
            }
        }, seconds, seconds, TimeUnit.SECONDS);
    }

    public void stop() {
        ScheduledExecutorService s = scheduler;
        if (s != null) s.shutdownNow();
        scheduler = null;
    }

    // ------------------------------------------------------------------ periodic

    /** Address and mDNS: detect IP changes, keep the advertisement current, refresh discovery. */
    public void tickAddress() {
        interfaces.monitorChanges();
        mdns.apply();
        discovery.monitorServices();
    }

    public void tickDns() {
        applications.reconcileDns(false);
    }

    public void tickProxy() {
        applications.reconcileApplications();
        applications.reconcileProxy();
    }

    /** Everything, now (the API's reconcile buttons, settings changes). */
    public void reconcileAll() {
        lock.lock();
        try {
            List<String> errors = new ArrayList<>();
            run(errors, "interfaces", interfaces::monitorChanges);
            run(errors, "mdns", mdns::apply);
            run(errors, "applications", applications::reconcileApplications);
            run(errors, "dns", () -> applications.reconcileDns(true));
            run(errors, "proxy", applications::reconcileProxy);
            run(errors, "discovery", discovery::monitorServices);
            lastErrors = List.copyOf(errors);
            lastReconciledAt = dev.shipyard.common.Time.now();
            events.publish(EventTypes.NETWORK_STATUS_CHANGED, null, null, Map.of("reason", "reconcile"));
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ IP changes

    /**
     * The LAN address changed: update Shipyard-owned DNS records, re-advertise mDNS, verify DNS
     * resolution and the proxy routes, record it in the audit log. Hostnames stay the same, so
     * applications keep working under their names.
     */
    void onAddressChange(NetworkInterfaceService.AddressChange c) {
        List<String> notes = new ArrayList<>();
        try {
            DnsRecordManager.ReconcileResult r = applications.reconcileDns(true);
            notes.add(r.updated() + r.created() + " DNS record(s) updated");
        } catch (RuntimeException e) {
            notes.add("DNS update failed: " + e.getMessage());
        }
        try {
            mdns.apply();
            mdns.reannounce();
        } catch (RuntimeException e) {
            notes.add("mDNS re-advertisement failed: " + e.getMessage());
        }
        ServerIdentity id = identity.identity();
        Optional<String> resolved = dns.resolve(id.fqdn());
        if (dns.provider().authoritative() && settings.get().automaticDns() && c.newAddress() != null) {
            notes.add(resolved.filter(c.newAddress()::equals).isPresent() ? id.fqdn() + " resolves to " + c.newAddress()
                    : id.fqdn() + " does not resolve to " + c.newAddress() + " yet");
        }
        int failing = 0;
        for (ProxyRoute route : routes.routes()) {
            if (!route.enabled() || !"ACTIVE".equals(route.status())) continue;
            ReverseProxyProvider.Result t = routes.test(route);
            if (!t.ok()) failing++;
        }
        notes.add(failing == 0 ? "proxy routes verified" : failing + " proxy route(s) failed their check");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("interface", c.interfaceName());
        meta.put("oldAddress", c.oldAddress());
        meta.put("newAddress", c.newAddress());
        meta.put("result", String.join("; ", notes));
        audit.record(AuditActions.IP_ADDRESS_CHANGED, "SERVER", id.id(), meta);
        identity.publishChanged(id);
        events.publish(EventTypes.NETWORK_STATUS_CHANGED, null, null, Map.of("reason", "address"));
    }

    // ------------------------------------------------------------------ status

    public NetworkStatus status() {
        ServerIdentity id = identity.identity();
        NetworkInterfaceService.Snapshot snap = interfaces.current();
        MdnsService.View m = mdns.view();
        Map<String, ComponentStatus> c = new LinkedHashMap<>();
        c.put("identity", ComponentStatus.of(ComponentHealth.HEALTHY, id.fqdn()));
        c.put("interfaces", interfaceStatus(snap));
        c.put("mdns", m.status());
        c.put("discovery", discovery.status());
        c.put("dns", dns.status());
        c.put("proxy", routes.status());
        int discovered = (int) discovery.discoverShipyardServers().stream().filter(s -> "ONLINE".equals(s.status())).count();
        return new NetworkStatus(id, settings.get(), c, snap, m, dns.provider().name(), dns.provider().displayName(), dns.provider().authoritative(),
                dns.records().stream().filter(r -> r.managedByShipyard()).count(), routes.provider().name(), routes.routes().size(), discovered,
                settings.get().managementHostname() ? ApplicationNetworkingService.managementHostname(id) : null, lastReconciledAt, lastErrors);
    }

    public Map<String, ComponentStatus> startupResults() {
        return startup;
    }

    static ComponentStatus interfaceStatus(NetworkInterfaceService.Snapshot s) {
        if (s.primaryAddress() == null) return ComponentStatus.of(ComponentHealth.DEGRADED,
                s.warnings().isEmpty() ? "LAN address unknown" : s.warnings().get(0));
        if (!s.warnings().isEmpty()) return ComponentStatus.of(ComponentHealth.DEGRADED, s.warnings().get(0));
        return ComponentStatus.of(ComponentHealth.HEALTHY, (s.preferred() == null ? "configured address" : s.preferred().name()) + " " + s.primaryAddress());
    }

    private interface Step {
        ComponentStatus run();
    }

    private static void step(Map<String, ComponentStatus> out, List<String> errors, String name, Step s) {
        try {
            out.put(name, s.run());
        } catch (RuntimeException e) {
            log.warn("[NETWORK] Startup step {} failed: {}", name, e.getMessage());
            out.put(name, ComponentStatus.of(ComponentHealth.UNAVAILABLE, e.getMessage()));
            errors.add(name + ": " + e.getMessage());
        }
    }

    private static void run(List<String> errors, String name, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("[NETWORK] Reconciling {} failed: {}", name, e.getMessage());
            errors.add(name + ": " + e.getMessage());
        }
    }
}
