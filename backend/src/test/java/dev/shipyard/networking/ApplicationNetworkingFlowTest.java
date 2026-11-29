package dev.shipyard.networking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import dev.shipyard.applications.ServiceRepository;
import dev.shipyard.common.BadRequestException;
import dev.shipyard.common.ConflictException;
import dev.shipyard.detection.ProjectDetector;
import dev.shipyard.dns.DnsProvider;
import dev.shipyard.dns.DnsRecord;
import dev.shipyard.events.EventTypes;
import dev.shipyard.proxy.ProxyRoute;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Deployment → hostname → DNS → reverse proxy → application, with mock providers and no
 * external infrastructure: the coordinated operation, rollback, ownership rules, IP changes,
 * failure states and reconciliation.
 */
class ApplicationNetworkingFlowTest {
    static final String HOST = "grafana.saturn.home.arpa";
    @TempDir Path dir;

    @Test
    void serverIdentityIsPersistentAndIndependentOfTheAddress() {
        NetworkingFixture f = new NetworkingFixture(dir);
        ServerIdentity id = f.identity.identity();
        assertThat(id.hostname()).isEqualTo("saturn");
        assertThat(id.configured()).isFalse();
        assertThat(id.mdnsHostname()).isEqualTo("saturn.local");
        assertThat(id.fqdn()).isEqualTo("saturn.home.arpa");
        assertThat(id.primaryAddress()).isEqualTo("10.251.2.10");
        assertThat(id.lanInterface()).isEqualTo("enp3s0");
        assertThat(id.detectedAddresses()).containsExactly("10.251.2.10"); // not loopback, not docker0

        f.mdnsProvider.setAddress("enp3s0", "10.251.2.20/24");
        f.interfaces.invalidate();
        // A fresh service on the same database: same id, new address.
        NetworkingFixture again = new NetworkingFixture(dir);
        assertThat(again.identity.identity().id()).isEqualTo(id.id());

        assertThat(f.identity.setHostname("jupiter").fqdn()).isEqualTo("jupiter.home.arpa");
        assertThat(f.identity.identity().id()).isEqualTo(id.id());
        assertThatThrownBy(() -> f.identity.setHostname("Jupiter")).isInstanceOf(BadRequestException.class);
        assertThat(f.identity.setHostname(null).hostname()).isEqualTo("saturn"); // back to the OS hostname
    }

    @Test
    void deploymentCreatesDnsRecordThenProxyRouteAndBecomesReady() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        List<String> log = new ArrayList<>();

        ApplicationNetworkingService.Exposure e = f.networking.expose(app, log::add);

        assertThat(e.state()).isEqualTo("READY");
        assertThat(e.steps()).containsExactly("DNS_CREATED", "PROXY_CREATED", "PROXY_VALIDATED", "READY");
        assertThat(e.hostname()).isEqualTo(HOST);
        assertThat(e.internalAddress()).isEqualTo("shipyard-grafana-web-1:3000");
        assertThat(e.url()).isEqualTo("http://" + HOST);
        assertThat(f.dnsProvider.resolve(HOST)).contains("10.251.2.10");
        assertThat(f.proxyProvider.live.get(HOST).upstream()).isEqualTo("shipyard-grafana-web-1:3000"); // container name, not its IP
        DnsRecord rec = f.dns.recordsFor(app).get(0);
        assertThat(rec.managedByShipyard()).isTrue();
        assertThat(rec.status()).isEqualTo("ACTIVE");
        assertThat(log).anyMatch(l -> l.contains("READY"));
        assertThat(f.events(EventTypes.DNS_RECORD_CREATED)).isEqualTo(1);
        assertThat(f.events(EventTypes.PROXY_ROUTE_CREATED)).isEqualTo(1);
    }

    @Test
    void updatingAnUpstreamPortAppliesImmediatelyAndPersistsAcrossReconciliation() throws Exception {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.networking.expose(app, null);
        ProxyRoute route = f.routes.route(HOST).orElseThrow();

        ProxyRoute updated = f.networking.updateUpstreamPort(route.id(), 8088);

        assertThat(updated.upstreamPort()).isEqualTo(8088);
        assertThat(f.proxyProvider.live.get(HOST).upstream()).isEqualTo("shipyard-grafana-web-1:8088");
        assertThat(f.jdbc.queryForObject("SELECT internal_port FROM application_services WHERE application_id = ?", Integer.class, app)).isEqualTo(8088);
        assertThat(f.jdbc.queryForObject("SELECT internal_port FROM deployments WHERE id = ?", Integer.class, "dep-grafana")).isEqualTo(8088);
        assertThat(f.networking.view(app).internalAddress()).isEqualTo("shipyard-grafana-web-1:8088");

        Path source = dir.resolve("future-deployment-source");
        Files.createDirectories(source);
        Files.writeString(source.resolve("package.json"), "{\"scripts\":{\"start\":\"node server.js\"},\"dependencies\":{\"express\":\"4\"}}");
        assertThat(new ProjectDetector().detect(source, new ServiceRepository(f.jdbc).primary(app)).port()).isEqualTo(8088);

        f.networking.reconcileApplications();
        f.networking.reconcileProxy();
        assertThat(f.routes.route(HOST).orElseThrow().upstreamPort()).isEqualTo(8088);
        assertThat(f.proxyProvider.live.get(HOST).upstream()).isEqualTo("shipyard-grafana-web-1:8088");
        assertThat(f.audit.recent(10, null)).anyMatch(a -> a.action().equals("APPLICATION_PROXY_ROUTE_CHANGED") && a.metadata().contains("8088"));
    }

    @Test
    void invalidOrUnappliedUpstreamPortChangesLeaveTheExistingRouteAndRuntimeSettingsAlone() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.networking.expose(app, null);
        ProxyRoute route = f.routes.route(HOST).orElseThrow();

        assertThatThrownBy(() -> f.networking.updateUpstreamPort(route.id(), 0)).isInstanceOf(BadRequestException.class);
        assertThat(f.proxyProvider.live.get(HOST).upstream()).isEqualTo("shipyard-grafana-web-1:3000");

        f.proxyProvider.failValidation = true;
        assertThatThrownBy(() -> f.networking.updateUpstreamPort(route.id(), 8088)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Could not apply proxy route");
        assertThat(f.routes.route(HOST).orElseThrow().upstreamPort()).isEqualTo(3000);
        assertThat(f.proxyProvider.live.get(HOST).upstream()).isEqualTo("shipyard-grafana-web-1:3000");
        assertThat(f.jdbc.queryForObject("SELECT internal_port FROM application_services WHERE application_id = ?", Integer.class, app)).isNull();
        assertThat(f.jdbc.queryForObject("SELECT internal_port FROM deployments WHERE id = ?", Integer.class, "dep-grafana")).isEqualTo(3000);
    }

    @Test
    void exposingAgainChangesNothing() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.networking.expose(app, null);
        int reloads = f.proxyProvider.reloads.get();
        for (int i = 0; i < 100; i++) f.networking.expose(app, null);
        assertThat(f.dnsProvider.creates.get()).isEqualTo(1);
        assertThat(f.dnsProvider.updates.get()).isZero();
        assertThat(f.proxyProvider.reloads.get()).isEqualTo(reloads);
        assertThat(f.dnsProvider.records).hasSize(1);
    }

    @Test
    void reconcilingAHundredTimesGivesTheSameConfigurationAsOnce() {
        NetworkingFixture f = new NetworkingFixture(dir);
        f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.deployedApp("jellyfin", "shipyard-jellyfin-web-1", 8096);
        f.reconciler.reconcileAll();
        List<DnsProvider.Record> once = List.copyOf(f.dnsProvider.records);
        Map<String, ?> routesOnce = Map.copyOf(f.proxyProvider.live);
        int creates = f.dnsProvider.creates.get();
        int reloads = f.proxyProvider.reloads.get();
        for (int i = 0; i < 100; i++) f.reconciler.reconcileAll();
        assertThat(f.dnsProvider.records).containsExactlyInAnyOrderElementsOf(once);
        assertThat(f.proxyProvider.live.keySet()).isEqualTo(routesOnce.keySet());
        assertThat(f.dnsProvider.creates.get()).isEqualTo(creates);
        assertThat(f.proxyProvider.reloads.get()).isEqualTo(reloads);
        // server, management hostname and both applications
        assertThat(once).extracting(DnsProvider.Record::hostname).containsExactlyInAnyOrder("saturn.home.arpa", "shipyard.saturn.home.arpa",
                "grafana.saturn.home.arpa", "jellyfin.saturn.home.arpa");
        assertThat(f.proxyProvider.platformHostnames).containsExactly("shipyard.saturn.home.arpa");
    }

    @Test
    void aFailedProxyRouteRemovesTheDnsRecordAndLeavesTheApplicationDegraded() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.proxyProvider.failValidation = true;

        ApplicationNetworkingService.Exposure e = f.networking.expose(app, null);

        assertThat(e.state()).isEqualTo("DEGRADED");
        assertThat(e.detail()).contains("Reverse proxy");
        assertThat(f.dnsProvider.resolve(HOST)).isEmpty();                 // rolled back
        assertThat(f.dns.recordsFor(app)).isEmpty();
        assertThat(f.proxyProvider.live).doesNotContainKey(HOST);
        assertThat(f.routes.route(HOST)).isEmpty();

        // The reconciler retries once the proxy works again.
        f.proxyProvider.failValidation = false;
        f.reconciler.tickProxy();
        assertThat(f.networking.view(app).state()).isEqualTo("READY");
        assertThat(f.dnsProvider.resolve(HOST)).contains("10.251.2.10");
    }

    @Test
    void aFailedReloadAlsoRollsBack() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.proxyProvider.failReload = true;
        assertThat(f.networking.expose(app, null).state()).isEqualTo("DEGRADED");
        assertThat(f.dnsProvider.records).isEmpty();
        assertThat(f.routes.route(HOST)).isEmpty();
    }

    @Test
    void withoutDnsTheApplicationIsNotExposedThroughTheProxy() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.dnsProvider.unavailable = true;

        ApplicationNetworkingService.Exposure e = f.networking.expose(app, null);

        assertThat(e.state()).isEqualTo("DEGRADED");
        assertThat(e.detail()).contains("DNS");
        assertThat(f.routes.route(HOST)).isEmpty();
        assertThat(f.proxyProvider.live).isEmpty();
        assertThat(f.dns.status().health()).isEqualTo(ComponentHealth.UNAVAILABLE);

        f.dnsProvider.unavailable = false;
        f.reconciler.tickProxy();
        assertThat(f.networking.view(app).state()).isEqualTo("READY");
        assertThat(f.proxyProvider.live).containsKey(HOST);
    }

    @Test
    void connectivityFailureIsDegradedNotReady() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.proxyProvider.failTest = true;
        ApplicationNetworkingService.Exposure e = f.networking.expose(app, null);
        assertThat(e.state()).isEqualTo("DEGRADED");
        assertThat(e.detail()).contains("Connectivity");
        // DNS and route stay: the configuration is valid, the application may just be slow.
        assertThat(f.dnsProvider.resolve(HOST)).isPresent();
        assertThat(f.proxyProvider.live).containsKey(HOST);
    }

    @Test
    void neverChangesOrDeletesRecordsShipyardDoesNotOwn() {
        NetworkingFixture f = new NetworkingFixture(dir);
        f.dnsProvider.foreign(HOST, "10.0.0.99");
        f.dnsProvider.foreign("saturn.home.arpa", "10.0.0.98");
        f.dnsProvider.foreign("printer.home.arpa", "10.0.0.50");
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);

        ApplicationNetworkingService.Exposure e = f.networking.expose(app, null);
        // Conflict detection picked a free name instead of overwriting the existing record.
        assertThat(e.hostname()).isEqualTo("grafana-2.saturn.home.arpa");
        f.reconciler.reconcileAll();
        f.networking.release(app);
        f.reconciler.reconcileAll();

        assertThat(f.dnsProvider.records).contains(new DnsProvider.Record(HOST, "A", "10.0.0.99", 0),
                new DnsProvider.Record("saturn.home.arpa", "A", "10.0.0.98", 0), new DnsProvider.Record("printer.home.arpa", "A", "10.0.0.50", 0));
        DnsRecord server = f.dns.records().stream().filter(r -> r.hostname().equals("saturn.home.arpa")).findFirst().orElseThrow();
        assertThat(server.status()).isEqualTo("CONFLICT");
        assertThat(f.dnsProvider.deletes.get()).isEqualTo(1); // only grafana-2, which Shipyard created
    }

    @Test
    void anIdenticalExistingRecordIsTrackedButNotOwned() {
        NetworkingFixture f = new NetworkingFixture(dir);
        f.dnsProvider.foreign("saturn.home.arpa", "10.251.2.10");
        f.reconciler.reconcileAll();
        DnsRecord server = f.dns.records().stream().filter(r -> r.hostname().equals("saturn.home.arpa")).findFirst().orElseThrow();
        assertThat(server.managedByShipyard()).isFalse();
        f.settings.update(new NetworkSettingsService.Patch(null, null, null, null, null, null, null, null, null, null, null, null, false, null));
        f.mdnsProvider.setAddress("enp3s0", "10.251.2.30/24");
        f.reconciler.tickAddress();
        assertThat(f.dnsProvider.records).contains(new DnsProvider.Record("saturn.home.arpa", "A", "10.251.2.10", 0)); // untouched
    }

    @Test
    void customHostnamesAreValidatedCheckedForConflictsAndMoveTheRecords() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String grafana = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        String jellyfin = f.deployedApp("jellyfin", "shipyard-jellyfin-web-1", 8096);
        f.networking.expose(grafana, null);
        f.networking.expose(jellyfin, null);

        ApplicationNetworkingService.Exposure e = f.networking.updateHostname(jellyfin, "media.home.arpa", null);
        assertThat(e.hostname()).isEqualTo("media.home.arpa");
        assertThat(e.custom()).isTrue();
        assertThat(e.state()).isEqualTo("READY");
        assertThat(f.dnsProvider.resolve("media.home.arpa")).contains("10.251.2.10");
        assertThat(f.dnsProvider.resolve("jellyfin.saturn.home.arpa")).isEmpty();
        assertThat(f.proxyProvider.live).containsKey("media.home.arpa").doesNotContainKey("jellyfin.saturn.home.arpa");

        assertThatThrownBy(() -> f.networking.updateHostname(jellyfin, HOST, null)).isInstanceOf(ConflictException.class)
                .hasMessageContaining("another application");
        assertThatThrownBy(() -> f.networking.updateHostname(jellyfin, "saturn.home.arpa", null)).hasMessageContaining("server's own name");
        assertThatThrownBy(() -> f.networking.updateHostname(jellyfin, "media.saturn.local", null)).isInstanceOf(BadRequestException.class);

        // A renamed server regenerates generated hostnames only.
        f.identity.setHostname("jupiter");
        f.networking.hostnamesChanged();
        assertThat(f.networking.view(grafana).hostname()).isEqualTo("grafana.jupiter.home.arpa");
        assertThat(f.networking.view(jellyfin).hostname()).isEqualTo("media.home.arpa");
        assertThat(f.dnsProvider.resolve("grafana.jupiter.home.arpa")).isPresent();
        assertThat(f.dnsProvider.resolve(HOST)).isEmpty();
        assertThat(f.dnsProvider.resolve("saturn.home.arpa")).isEmpty();
        assertThat(f.dnsProvider.resolve("jupiter.home.arpa")).contains("10.251.2.10");

        // Turning the hostname off withdraws it; the empty string returns to the generated name.
        assertThat(f.networking.updateHostname(jellyfin, null, false).state()).isEqualTo("DISABLED");
        assertThat(f.dnsProvider.resolve("media.home.arpa")).isEmpty();
        assertThat(f.networking.updateHostname(jellyfin, "", true).hostname()).isEqualTo("jellyfin.jupiter.home.arpa");
    }

    @Test
    void removingAnApplicationRemovesItsRouteAndOwnedRecords() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.networking.expose(app, null);
        f.networking.release(app);
        assertThat(f.proxyProvider.live).doesNotContainKey(HOST);
        assertThat(f.routes.routes()).isEmpty();
        assertThat(f.dnsProvider.resolve(HOST)).isEmpty();
        assertThat(f.dns.recordsFor(app)).isEmpty();
        assertThat(f.hostnames.get(app)).isEmpty();
        assertThat(f.events(EventTypes.PROXY_ROUTE_DELETED)).isEqualTo(1);
        assertThat(f.events(EventTypes.DNS_RECORD_DELETED)).isEqualTo(1);
    }

    @Test
    void anAddressChangeUpdatesManagedRecordsAndReAdvertisesMdns() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.reconciler.startupReconciliation();
        assertThat(f.dnsProvider.resolve(HOST)).contains("10.251.2.10");

        f.mdnsProvider.setAddress("enp3s0", "10.251.2.20/24");
        f.reconciler.tickAddress();

        assertThat(f.dnsProvider.resolve(HOST)).contains("10.251.2.20");
        assertThat(f.dnsProvider.resolve("saturn.home.arpa")).contains("10.251.2.20");
        assertThat(f.dnsProvider.records.stream().filter(r -> r.hostname().equals(HOST))).hasSize(1);
        assertThat(f.mdnsProvider.reannounces.get()).isEqualTo(1);
        assertThat(f.networking.view(app).hostname()).isEqualTo(HOST); // the hostname stays
        assertThat(f.audit.recent(10, null)).anyMatch(a -> a.action().equals("IP_ADDRESS_CHANGED") && a.metadata().contains("10.251.2.20"));
        assertThat(f.events(EventTypes.DNS_RECORD_UPDATED)).isGreaterThanOrEqualTo(3);
    }

    @Test
    void startupSurvivesEveryComponentBeingDown() {
        NetworkingFixture f = new NetworkingFixture(dir);
        f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.mdnsProvider.running = false;
        f.dnsProvider.unavailable = true;
        f.proxyProvider.failReload = true;
        f.settings.update(new NetworkSettingsService.Patch(null, null, "10.251.2.10", null, null, null, null, null, null, null, null, null, null, null));

        Map<String, ComponentStatus> r = f.reconciler.startupReconciliation();

        assertThat(r).containsKeys("identity", "interfaces", "mdns", "dns", "applications", "dnsRecords", "proxy");
        assertThat(r.get("mdns").health()).isEqualTo(ComponentHealth.DEGRADED);
        assertThat(r.get("dns").health()).isEqualTo(ComponentHealth.UNAVAILABLE);
        NetworkingReconciler.NetworkStatus st = f.reconciler.status();
        assertThat(st.components().get("mdns").health()).isEqualTo(ComponentHealth.DEGRADED);
        assertThat(st.components().get("dns").health()).isEqualTo(ComponentHealth.UNAVAILABLE);
        assertThat(st.components().get("discovery").health()).isEqualTo(ComponentHealth.DEGRADED);
        assertThat(st.identity().fqdn()).isEqualTo("saturn.home.arpa");
    }

    @Test
    void advertisesTheServerOnTheLanInterfaceWithTxtMetadata() {
        NetworkingFixture f = new NetworkingFixture(dir);
        f.mdns.apply();
        MdnsProvider.Advertisement ad = f.mdnsProvider.last;
        assertThat(ad.enabled()).isTrue();
        assertThat(ad.hostname()).isEqualTo("saturn");
        assertThat(ad.interfaces()).containsExactly("enp3s0");
        assertThat(ad.browseTypes()).containsExactly("_shipyard._tcp");
        MdnsProvider.ServiceAdvertisement s = ad.services().get(0);
        assertThat(s.type()).isEqualTo("_shipyard._tcp");
        assertThat(s.instance()).isEqualTo("Shipyard on saturn");
        assertThat(s.txt()).containsKeys("version", "serverId", "hostname", "protocol", "api").containsEntry("api", "v1")
                .containsEntry("serverId", f.identity.serverId()).containsEntry("hostname", "saturn");
        int applies = f.mdnsProvider.applies.get();
        f.mdns.apply();
        assertThat(f.mdnsProvider.applies.get()).isEqualTo(applies);

        f.settings.update(new NetworkSettingsService.Patch(null, null, null, null, null, null, null, null, null, false, null, null, null, null));
        f.mdns.apply();
        assertThat(f.mdnsProvider.last.enabled()).isFalse();
        assertThat(f.mdns.view().status().health()).isEqualTo(ComponentHealth.DISABLED);
    }

    @Test
    void endToEndTheApplicationAnswersAtItsHostnameUntilItIsRemoved() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] b = "hello from grafana".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            NetworkingFixture f = new NetworkingFixture(dir);
            f.proxyProvider.forward = true;
            // Deploy: the "container" is the local HTTP server.
            String app = f.deployedApp("grafana", "127.0.0.1", server.getAddress().getPort());
            ApplicationNetworkingService.Exposure e = f.networking.expose(app, null);
            assertThat(e.state()).isEqualTo("READY");
            // DNS resolves to the server, the proxy routes the hostname to the application.
            assertThat(f.dnsProvider.resolve(HOST)).contains(f.identity.identity().primaryAddress());
            assertThat(f.proxyProvider.request(HOST)).contains(200);
            assertThat(f.proxyProvider.body(HOST)).contains("hello from grafana");
            assertThat(f.networking.test(app).state()).isEqualTo("READY");

            // Remove: route, then DNS record, then the application.
            f.networking.release(app);
            assertThat(f.proxyProvider.request(HOST)).isEmpty();
            assertThat(f.dnsProvider.resolve(HOST)).isEmpty();
            f.jdbc.update("DELETE FROM applications WHERE id = ?", app);
            f.reconciler.reconcileAll();
            assertThat(f.dnsProvider.records).extracting(DnsProvider.Record::hostname).doesNotContain(HOST);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void applicationHostnamesCanBeTurnedOff() {
        NetworkingFixture f = new NetworkingFixture(dir);
        String app = f.deployedApp("grafana", "shipyard-grafana-web-1", 3000);
        f.networking.expose(app, null);
        f.settings.update(new NetworkSettingsService.Patch(null, null, null, null, null, null, null, null, null, null, null, false, null, null));
        f.reconciler.reconcileAll();
        assertThat(f.networking.view(app).state()).isEqualTo("DISABLED");
        assertThat(f.proxyProvider.live).doesNotContainKey(HOST);
        assertThat(f.dnsProvider.resolve(HOST)).isEmpty();
    }
}
