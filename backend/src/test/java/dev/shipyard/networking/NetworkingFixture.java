package dev.shipyard.networking;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.shipyard.applications.ApplicationRepository;
import dev.shipyard.applications.ServiceRepository;
import dev.shipyard.audit.AuditService;
import dev.shipyard.config.PlatformProperties;
import dev.shipyard.deployments.DeploymentRepository;
import dev.shipyard.dns.DnsProvider;
import dev.shipyard.dns.DnsProviders;
import dev.shipyard.dns.DnsRecordManager;
import dev.shipyard.dns.DnsRecordRepository;
import dev.shipyard.domains.DomainRepository;
import dev.shipyard.domains.PublicUrls;
import dev.shipyard.events.EventBus;
import dev.shipyard.events.PlatformEvent;
import dev.shipyard.proxy.ProxyRouteManager;
import dev.shipyard.proxy.ProxyRouteRepository;
import dev.shipyard.security.SecretCipher;
import dev.shipyard.storage.StorageLayout;
import dev.shipyard.testing.MockDnsProvider;
import dev.shipyard.testing.MockMdnsProvider;
import dev.shipyard.testing.MockReverseProxyProvider;
import dev.shipyard.testing.TestDb;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.jdbc.core.JdbcTemplate;

/** The real networking services on a temporary SQLite database, with mock mDNS, DNS and proxy. No Spring. */
final class NetworkingFixture {
    final JdbcTemplate jdbc;
    final PlatformProperties platform;
    final NetworkProperties props;
    final EventBus events = new EventBus(new ObjectMapper());
    final List<PlatformEvent> published = new CopyOnWriteArrayList<>();
    final MockMdnsProvider mdnsProvider = new MockMdnsProvider();
    final MockDnsProvider dnsProvider = new MockDnsProvider();
    final MockReverseProxyProvider proxyProvider = new MockReverseProxyProvider();
    final NetworkSettingsService settings;
    final NetworkInterfaceService interfaces;
    final ServerIdentityService identity;
    final DnsRecordManager dns;
    final ProxyRouteManager routes;
    final ApplicationHostnameService hostnames;
    final ApplicationNetworkingService networking;
    final MdnsService mdns;
    final ServiceDiscoveryService discovery;
    final NetworkingReconciler reconciler;
    final AuditService audit;

    NetworkingFixture(Path dir) {
        jdbc = TestDb.create(dir);
        platform = new PlatformProperties(dir.toString(), "http://localhost:8080", null, null, null, null, null, null, false, null, null,
                0, 0, 0, false, null, null, null, 80, false, null);
        props = NetworkProperties.defaults();
        events.subscribe(published::add);
        StorageLayout layout = new StorageLayout(platform);
        audit = new AuditService(jdbc, new ObjectMapper());
        settings = new NetworkSettingsService(jdbc, props, new SecretCipher(layout), layout);
        interfaces = new NetworkInterfaceService(mdnsProvider, settings, events, List::of, false);
        identity = new ServerIdentityService(jdbc, settings, interfaces, mdnsProvider, props, events, audit);
        DnsProviders providers = new DnsProviders() {
            @Override public DnsProvider current() { return dnsProvider; }
            @Override public DnsProvider forName(String name) { return dnsProvider; }
        };
        dns = new DnsRecordManager(new DnsRecordRepository(jdbc), providers, settings, events);
        routes = new ProxyRouteManager(new ProxyRouteRepository(jdbc), proxyProvider, events);
        hostnames = new ApplicationHostnameService(new ApplicationHostnameRepository(jdbc), identity, settings, new DomainRepository(jdbc), dns, routes);
        networking = new ApplicationNetworkingService(new ApplicationRepository(jdbc), new ServiceRepository(jdbc), new DeploymentRepository(jdbc),
                hostnames, dns, routes, interfaces, identity, settings, new PublicUrls(platform), events, audit);
        mdns = new MdnsService(mdnsProvider, identity, interfaces, settings, props, platform, events);
        discovery = new ServiceDiscoveryService(mdnsProvider, identity, settings, events);
        reconciler = new NetworkingReconciler(interfaces, identity, mdns, discovery, dns, routes, networking, settings, props, events, audit);
    }

    /** Inserts an application with a running deployment: static, or a server container on {@code port}. */
    String deployedApp(String slug, String container, Integer port) {
        String id = "app-" + slug;
        String service = "svc-" + slug;
        String dep = "dep-" + slug;
        jdbc.update("INSERT INTO applications(id, slug, name, status, created_at, updated_at) VALUES (?,?,?,?,?,?)",
                id, slug, slug.substring(0, 1).toUpperCase() + slug.substring(1), "RUNNING", "t", "t");
        jdbc.update("INSERT INTO application_services(id, application_id, name, created_at, updated_at) VALUES (?,?,?,?,?)", service, id, "web", "t", "t");
        jdbc.update("INSERT INTO deployments(id, application_id, service_id, number, branch, source, status, project_type, container_name, internal_port,"
                        + " created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                dep, id, service, 1, "main", "MANUAL", "RUNNING", container == null ? "STATIC" : "SERVER", container, port, "t");
        jdbc.update("UPDATE applications SET current_deployment_id = ? WHERE id = ?", dep, id);
        return id;
    }

    long events(String type) {
        return published.stream().filter(e -> e.type().equals(type)).count();
    }
}
