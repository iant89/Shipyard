package dev.shipyard.networking;

import dev.shipyard.applications.ApplicationRepository;
import dev.shipyard.audit.AuditActions;
import dev.shipyard.audit.AuditService;
import dev.shipyard.dns.DnsProvider;
import dev.shipyard.dns.DnsRecord;
import dev.shipyard.dns.DnsRecordManager;
import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import dev.shipyard.proxy.ProxyRoute;
import dev.shipyard.proxy.ProxyRouteManager;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Networking API (administrators only, like every /api endpoint). Credentials are write-only:
 * the Pi-hole password can be set or cleared but is never returned.
 */
@RestController
public class NetworkController {
    public record IdentityRequest(String hostname) {}
    public record HostnameRequest(String hostname, Boolean enabled) {}
    public record HostnameCheck(String hostname) {}
    public record ProxyRoutePortRequest(Integer upstreamPort) {}
    public record DnsRecordView(String id, String hostname, String type, String value, String application, String applicationId,
                                String status, String detail, boolean managed, String provider, String updatedAt) {}

    private final NetworkingReconciler reconciler;
    private final ServerIdentityService identity;
    private final NetworkInterfaceService interfaces;
    private final NetworkSettingsService settings;
    private final MdnsService mdns;
    private final ServiceDiscoveryService discovery;
    private final DnsRecordManager dns;
    private final ProxyRouteManager routes;
    private final ApplicationNetworkingService networking;
    private final ApplicationHostnameService hostnames;
    private final ApplicationRepository applications;
    private final AuditService audit;
    private final EventBus events;

    public NetworkController(NetworkingReconciler reconciler, ServerIdentityService identity, NetworkInterfaceService interfaces,
                             NetworkSettingsService settings, MdnsService mdns, ServiceDiscoveryService discovery, DnsRecordManager dns,
                             ProxyRouteManager routes, ApplicationNetworkingService networking, ApplicationHostnameService hostnames,
                             ApplicationRepository applications, AuditService audit, EventBus events) {
        this.reconciler = reconciler;
        this.identity = identity;
        this.interfaces = interfaces;
        this.settings = settings;
        this.mdns = mdns;
        this.discovery = discovery;
        this.dns = dns;
        this.routes = routes;
        this.networking = networking;
        this.hostnames = hostnames;
        this.applications = applications;
        this.audit = audit;
        this.events = events;
    }

    // ------------------------------------------------------------------ overview, identity, interfaces, settings

    @GetMapping("/api/network")
    NetworkingReconciler.NetworkStatus status() {
        return reconciler.status();
    }

    @GetMapping("/api/network/interfaces")
    NetworkInterfaceService.Snapshot interfaces() {
        interfaces.monitorChanges();
        return interfaces.current();
    }

    @GetMapping("/api/network/identity")
    ServerIdentity identity() {
        return identity.identity();
    }

    @PutMapping("/api/network/identity")
    ServerIdentity setIdentity(@RequestBody IdentityRequest req) {
        String before = identity.identity().fqdn();
        ServerIdentity id = identity.setHostname(req.hostname());
        if (!before.equals(id.fqdn())) changedNames();
        else mdns.apply();
        return identity.identity();
    }

    @GetMapping("/api/network/settings")
    NetworkSettings settings() {
        return settings.get();
    }

    @PutMapping("/api/network/settings")
    NetworkSettings updateSettings(@RequestBody NetworkSettingsService.Patch patch) {
        NetworkSettings before = settings.get();
        String fqdnBefore = identity.identity().fqdn();
        NetworkSettings after = settings.update(patch);
        Map<String, Object> changed = new LinkedHashMap<>();
        if (!Objects.equals(before.dnsDomain(), after.dnsDomain())) changed.put("dnsDomain", after.dnsDomain());
        if (!Objects.equals(before.lanInterface(), after.lanInterface())) changed.put("lanInterface", after.lanInterface());
        if (!Objects.equals(before.lanAddress(), after.lanAddress())) changed.put("lanAddress", after.lanAddress());
        if (!Objects.equals(before.dnsProvider(), after.dnsProvider())) changed.put("dnsProvider", after.dnsProvider());
        if (!Objects.equals(before.piholeUrl(), after.piholeUrl())) changed.put("piholeUrl", after.piholeUrl());
        if (patch.piholePassword() != null && !patch.piholePassword().isBlank()) changed.put("piholePassword", "changed");
        if (before.automaticDns() != after.automaticDns()) changed.put("automaticDns", after.automaticDns());
        if (before.automaticMdns() != after.automaticMdns()) changed.put("automaticMdns", after.automaticMdns());
        if (before.automaticDiscovery() != after.automaticDiscovery()) changed.put("automaticDiscovery", after.automaticDiscovery());
        if (before.applicationHostnames() != after.applicationHostnames()) changed.put("applicationHostnames", after.applicationHostnames());
        if (before.managementHostname() != after.managementHostname()) changed.put("managementHostname", after.managementHostname());
        if (!changed.isEmpty()) audit.record(AuditActions.NETWORK_SETTINGS_CHANGED, "SERVER", identity.serverId(), changed);
        interfaces.invalidate();
        dns.invalidate();
        if (!fqdnBefore.equals(identity.identity().fqdn())) changedNames();
        else reconciler.reconcileAll();
        return after;
    }

    private void changedNames() {
        networking.hostnamesChanged();
        mdns.apply();
        events.publish(EventTypes.NETWORK_STATUS_CHANGED, null, null, Map.of("reason", "hostname"));
    }

    // ------------------------------------------------------------------ DNS

    @GetMapping("/api/network/dns")
    Map<String, Object> dns() {
        DnsProvider p = dns.provider();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider", p.name());
        m.put("providerName", p.displayName());
        m.put("authoritative", p.authoritative());
        m.put("domain", settings.get().dnsDomain());
        m.put("status", dns.status());
        m.put("managedRecords", dns.records().stream().filter(DnsRecord::managedByShipyard).count());
        m.put("automatic", settings.get().automaticDns());
        return m;
    }

    @PostMapping("/api/network/dns/test")
    DnsProvider.ConnectionResult testDns() {
        return dns.testConnection();
    }

    @GetMapping("/api/network/dns/records")
    List<DnsRecordView> records() {
        Map<String, String> names = new LinkedHashMap<>();
        applications.findAll().forEach(a -> names.put(a.id(), a.name()));
        return dns.records().stream().map(r -> new DnsRecordView(r.id(), r.hostname(), r.recordType(), r.value(),
                r.applicationId() == null ? null : names.getOrDefault(r.applicationId(), r.applicationId()), r.applicationId(), r.status(),
                r.detail(), r.managedByShipyard(), r.provider(), r.updatedAt())).toList();
    }

    @PostMapping("/api/network/dns/reconcile")
    DnsRecordManager.ReconcileResult reconcileDns() {
        DnsRecordManager.ReconcileResult r = networking.reconcileDns(true);
        if (r.created() + r.updated() + r.deleted() > 0) {
            audit.record(AuditActions.DNS_RECORDS_RECONCILED, "SERVER", identity.serverId(),
                    Map.of("created", r.created(), "updated", r.updated(), "deleted", r.deleted()));
        }
        events.publish(EventTypes.NETWORK_STATUS_CHANGED, null, null, Map.of("reason", "dns"));
        return r;
    }

    // ------------------------------------------------------------------ mDNS and discovery

    @GetMapping("/api/network/mdns")
    MdnsService.View mdns() {
        return mdns.view();
    }

    @PostMapping("/api/network/mdns/start")
    MdnsService.View startMdns() {
        updateSettings(new NetworkSettingsService.Patch(null, null, null, null, null, null, null, null, null, true, null, null, null, null));
        return mdns.view();
    }

    @PostMapping("/api/network/mdns/stop")
    MdnsService.View stopMdns() {
        updateSettings(new NetworkSettingsService.Patch(null, null, null, null, null, null, null, null, null, false, null, null, null, null));
        return mdns.view();
    }

    @GetMapping("/api/network/discovery")
    Map<String, Object> discovery() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", discovery.status());
        m.put("servers", discovery.monitorServices());
        return m;
    }

    @PostMapping("/api/network/discovery/refresh")
    Map<String, Object> refreshDiscovery() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("servers", discovery.refresh());
        m.put("status", discovery.status());
        return m;
    }

    // ------------------------------------------------------------------ proxy

    @GetMapping("/api/network/proxy")
    Map<String, Object> proxy() {
        Map<String, String> names = new LinkedHashMap<>();
        applications.findAll().forEach(a -> names.put(a.id(), a.name()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("provider", routes.provider().name());
        m.put("managed", routes.provider().managed());
        m.put("status", routes.status());
        m.put("platformHostnames", networking.platformHostnames());
        m.put("routes", routes.routes().stream().map(r -> routeView(r, names.get(r.applicationId()))).toList());
        return m;
    }

    @PostMapping("/api/network/proxy/reconcile")
    Map<String, Object> reconcileProxy() {
        networking.reconcileApplications();
        networking.reconcileProxy();
        events.publish(EventTypes.NETWORK_STATUS_CHANGED, null, null, Map.of("reason", "proxy"));
        return proxy();
    }

    @PutMapping("/api/network/proxy/routes/{routeId}")
    Map<String, Object> updateProxyRoutePort(@PathVariable String routeId, @RequestBody ProxyRoutePortRequest req) {
        ProxyRoute route = networking.updateUpstreamPort(routeId, req.upstreamPort());
        return routeView(route, applications.get(route.applicationId()).name());
    }

    @PostMapping("/api/network/reconcile")
    NetworkingReconciler.NetworkStatus reconcile() {
        reconciler.reconcileAll();
        return reconciler.status();
    }

    // ------------------------------------------------------------------ per application

    @GetMapping("/api/applications/{id}/network")
    ApplicationNetworkingService.Exposure applicationNetwork(@PathVariable String id) {
        applications.get(id);
        return networking.view(id);
    }

    @PutMapping("/api/applications/{id}/network")
    ApplicationNetworkingService.Exposure updateApplicationNetwork(@PathVariable String id, @RequestBody HostnameRequest req) {
        return networking.updateHostname(id, req.hostname(), req.enabled());
    }

    @PostMapping("/api/applications/{id}/network/check")
    Map<String, Object> checkHostname(@PathVariable String id, @RequestBody HostnameCheck req) {
        List<String> problems = hostnames.check(applications.get(id), req.hostname());
        return Map.of("hostname", req.hostname() == null ? "" : req.hostname(), "available", problems.isEmpty(), "problems", problems);
    }

    @PostMapping("/api/applications/{id}/network/test")
    ApplicationNetworkingService.Exposure testApplicationNetwork(@PathVariable String id) {
        applications.get(id);
        return networking.test(id);
    }

    private static Map<String, Object> routeView(ProxyRoute r, String application) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("hostname", r.hostname());
        m.put("upstream", r.upstream());
        m.put("upstreamHost", r.upstreamHost());
        m.put("upstreamPort", r.upstreamPort());
        m.put("protocol", r.protocol());
        m.put("applicationId", r.applicationId());
        m.put("application", application);
        m.put("enabled", r.enabled());
        m.put("tlsEnabled", r.tlsEnabled());
        m.put("status", r.status());
        m.put("detail", r.detail());
        m.put("updatedAt", r.updatedAt());
        return m;
    }
}
