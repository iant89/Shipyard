package dev.shipyard.caddy;

import dev.shipyard.applications.Application;
import dev.shipyard.applications.ApplicationRepository;
import dev.shipyard.applications.ApplicationStatus;
import dev.shipyard.config.PlatformProperties;
import dev.shipyard.deployments.Deployment;
import dev.shipyard.deployments.DeploymentRepository;
import dev.shipyard.domains.Domain;
import dev.shipyard.domains.DomainRepository;
import dev.shipyard.mdns.MdnsHostnames;
import dev.shipyard.proxy.ProxyRoute;
import dev.shipyard.proxy.ProxyRouteTable;
import dev.shipyard.storage.StorageLayout;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * Generates the Caddy configuration from platform state and applies it
 * through Caddy's admin API. The generated Caddyfile is also written to
 * {@code caddy/Caddyfile} so Caddy starts with the latest routes after a restart.
 */
@Component
public class CaddyManager {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(CaddyManager.class);

    public record ReloadResult(boolean applied, String message, String config) {}

    private final PlatformProperties props;
    private final StorageLayout layout;
    private final ApplicationRepository applications;
    private final DeploymentRepository deployments;
    private final DomainRepository domains;
    private final ExecutorService async = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("caddy-reload").factory());
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .proxy(java.net.ProxySelector.of(null)).build();
    private volatile String lastStatus = "Not applied yet";
    private final MdnsHostnames mdns;
    private final ProxyRouteTable routeTable;
    private volatile List<String> platformHosts = List.of();

    public CaddyManager(PlatformProperties props, StorageLayout layout, ApplicationRepository applications,
                        DeploymentRepository deployments, DomainRepository domains, MdnsHostnames mdns) {
        this(props, layout, applications, deployments, domains, mdns, null);
    }

    @Autowired
    public CaddyManager(PlatformProperties props, StorageLayout layout, @Lazy ApplicationRepository applications,
                        @Lazy DeploymentRepository deployments, @Lazy DomainRepository domains, MdnsHostnames mdns, ProxyRouteTable routeTable) {
        this.routeTable = routeTable;
        this.mdns = mdns;
        this.props = props;
        this.layout = layout;
        this.applications = applications;
        this.deployments = deployments;
        this.domains = domains;
    }

    public String lastStatus() {
        return lastStatus;
    }

    public void reloadAsync() {
        async.submit(() -> {
            for (int attempt = 1; attempt <= 5; attempt++) {
                try {
                    ReloadResult r = reload();
                    if (r.applied() || props.caddyAdminUrl() == null || props.caddyAdminUrl().isBlank()) return;
                } catch (RuntimeException e) {
                    log.warn("Caddy reload failed (attempt {})", attempt, e);
                }
                try {
                    Thread.sleep(1000L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    /** LAN hostnames the platform UI is also served at (the management hostname). */
    public void setPlatformHosts(List<String> hosts) {
        platformHosts = hosts == null ? List.of() : List.copyOf(hosts);
    }

    public List<String> platformHosts() {
        return platformHosts;
    }

    /**
     * Checks a configuration with Caddy's admin API ({@code POST /adapt}) without applying it.
     * Without an admin API there is nothing to check against: reported as valid, unverified.
     */
    public ReloadResult validate() {
        String config = render();
        String admin = props.caddyAdminUrl();
        if (admin == null || admin.isBlank()) return new ReloadResult(true, "Not verified: Caddy admin API not configured", config);
        try {
            var r = post(admin, "/adapt", config.getBytes(StandardCharsets.UTF_8));
            if (r.status() >= 200 && r.status() < 300) return new ReloadResult(true, "Configuration is valid", config);
            return new ReloadResult(false, "Caddy rejected the configuration (HTTP " + r.status() + "): " + r.body(), config);
        } catch (IOException e) {
            return new ReloadResult(false, "Could not reach Caddy admin API: " + e.getMessage(), config);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ReloadResult(false, "Interrupted", config);
        }
    }

    private record AdminResponse(int status, String body) {}

    private AdminResponse post(String admin, String path, byte[] body) throws IOException, InterruptedException {
        if (admin.startsWith("unix:")) {
            var r = UnixSocketHttp.post(Path.of(admin.substring("unix:".length()).replaceFirst("^//", "/")), path, "text/caddyfile", body);
            return new AdminResponse(r.status(), r.body());
        }
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(admin.replaceAll("/$", "") + path))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "text/caddyfile")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
        return new AdminResponse(r.statusCode(), r.body());
    }

    public ReloadResult reload() {
        lock.lock();
        try {
            String config = render();
            syncMdns();
            Path file = layout.caddyDir().resolve("Caddyfile");
            try {
                Files.writeString(file, config);
            } catch (IOException e) {
                log.warn("Could not write {}", file, e);
            }
            String admin = props.caddyAdminUrl();
            if (admin == null || admin.isBlank()) {
                lastStatus = "Caddy admin API not configured; Caddyfile written to " + file;
                return new ReloadResult(false, lastStatus, config);
            }
            try {
                AdminResponse r = post(admin, "/load", config.getBytes(StandardCharsets.UTF_8));
                int status = r.status();
                String response = r.body();
                if (status >= 200 && status < 300) {
                    lastStatus = "Applied at " + java.time.Instant.now();
                    return new ReloadResult(true, "Caddy configuration applied", config);
                }
                lastStatus = "Caddy rejected configuration (HTTP " + status + "): " + response;
                return new ReloadResult(false, lastStatus, config);
            } catch (IOException e) {
                lastStatus = "Could not reach Caddy admin API: " + e.getMessage();
                return new ReloadResult(false, lastStatus, config);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new ReloadResult(false, "Interrupted", config);
            }
        } finally {
            lock.unlock();
        }
    }

    public String render() {
        boolean https = props.https();
        List<CaddyRoute> routes = new ArrayList<>();
        for (Application app : applications.findAll()) {
            List<CaddyRoute.Host> hosts = new ArrayList<>();
            for (Domain d : domains.findByApplication(app.id())) hosts.add(new CaddyRoute.Host(d.hostname(), d.tlsEnabled()));
            if (props.baseDomain() != null && !props.baseDomain().isBlank()) {
                String h = app.slug() + "." + props.baseDomain().strip();
                if (hosts.stream().noneMatch(x -> x.hostname().equals(h))) hosts.add(new CaddyRoute.Host(h, https));
            }
            // LAN hostnames (grafana.saturn.home.arpa) share the application's site block, so they get the same
            // maintenance page, static root or upstream as its other domains.
            if (routeTable != null) {
                for (ProxyRoute r : routeTable.forApplication(app.id())) {
                    if (hosts.stream().noneMatch(x -> x.hostname().equalsIgnoreCase(r.hostname()))) {
                        hosts.add(new CaddyRoute.Host(r.hostname(), https && r.tlsEnabled()));
                    }
                }
            }
            if (hosts.isEmpty()) continue;
            if (app.status().isUpdating()) {
                routes.add(CaddyRoute.maintenance(app.slug(), hosts));
                continue;
            }
            Deployment current = app.currentDeploymentId() == null ? null : deployments.findById(app.currentDeploymentId()).orElse(null);
            if (current == null) {
                routes.add(new CaddyRoute(app.slug(), hosts, null, null, "Application has not been deployed yet"));
            } else if (app.status() == ApplicationStatus.STOPPED) {
                routes.add(new CaddyRoute(app.slug(), hosts, null, null, "Application is stopped"));
            } else if (current.isStatic()) {
                routes.add(new CaddyRoute(app.slug(), hosts, current.artifactPath(), null, null));
            } else {
                routes.add(new CaddyRoute(app.slug(), hosts, null, current.containerName() + ":" + current.internalPort(), null));
            }
        }
        return CaddyConfigGenerator.generate(adminDirective(), https, props.acmeEmail(), props.platformDomain(), props.platformUpstream(),
                platformHosts, routes);
    }

    /** .local hostnames of running or updating applications are published with mDNS; the rest withdrawn. */
    private void syncMdns() {
        try {
            List<String> published = new ArrayList<>();
            for (Application app : applications.findAll()) {
                if (app.status() == ApplicationStatus.STOPPED
                        || (app.currentDeploymentId() == null && !app.status().isUpdating())) continue;
                for (Domain d : domains.findByApplication(app.id())) published.add(d.hostname());
                if (props.baseDomain() != null && !props.baseDomain().isBlank()) published.add(app.slug() + "." + props.baseDomain().strip());
            }
            mdns.sync(published);
        } catch (RuntimeException e) {
            log.warn("Could not update the mDNS hostnames", e);
        }
    }

    /** The admin directive must keep Caddy listening where the platform will reach it next time. */
    private String adminDirective() {
        String admin = props.caddyAdminUrl();
        if (admin == null || admin.isBlank()) return null;
        if (admin.startsWith("unix:")) return "unix/" + admin.substring("unix:".length()).replaceFirst("^/+", "/");
        URI u = URI.create(admin);
        return "0.0.0.0:" + (u.getPort() > 0 ? u.getPort() : 2019);
    }
}
