package dev.shipyard.deployments;

import dev.shipyard.settings.SettingsService;
import dev.shipyard.applications.Application;
import dev.shipyard.applications.ApplicationRepository;
import dev.shipyard.caddy.CaddyManager;
import dev.shipyard.config.PlatformProperties;
import dev.shipyard.runtime.ContainerRuntime;
import dev.shipyard.storage.StorageLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Startup reconciliation and periodic cleanup (CleanupWorker). */
@Component
public class PlatformLifecycle {
    private static final Logger log = LoggerFactory.getLogger(PlatformLifecycle.class);

    private final ContainerRuntime runtime;
    private final CaddyManager caddy;
    private final ApplicationRepository applications;
    private final DeploymentRepository deployments;
    private final StorageLayout layout;
    private final PlatformProperties props;
    private final SettingsService settings;

    public PlatformLifecycle(ContainerRuntime runtime, CaddyManager caddy, ApplicationRepository applications,
                             DeploymentRepository deployments, StorageLayout layout, PlatformProperties props, SettingsService settings) {
        this.runtime = runtime;
        this.caddy = caddy;
        this.applications = applications;
        this.deployments = deployments;
        this.layout = layout;
        this.props = props;
        this.settings = settings;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onStart() {
        if (runtime.available()) {
            try {
                runtime.ensureNetwork(props.dockerNetwork());
            } catch (RuntimeException e) {
                log.warn("Could not ensure docker network {}: {}", props.dockerNetwork(), e.getMessage());
            }
        } else {
            log.warn("Docker is not reachable; builds and server applications will fail until it is");
        }
        clearStaleCaddyfile();
        caddy.reloadAsync();
    }

    /**
     * Caddy starts from the generated Caddyfile, which is applied before Shipyard
     * exists. After switching to plain HTTP that old file can still contain TLS
     * site blocks and a pinned 443 listener, leaving Caddy on HTTPS. Remove it so
     * Caddy falls back to the bootstrap file until the first reload.
     */
    private void clearStaleCaddyfile() {
        if (props.https()) return;
        Path file = layout.caddyDir().resolve("Caddyfile");
        try {
            if (!Files.exists(file)) return;
            String config = Files.readString(file);
            if (!config.contains("auto_https off") || config.contains("https_port")) {
                Files.delete(file);
                log.info("HTTPS is disabled; removed the previous Caddyfile at {} so Caddy restarts without TLS", file);
            }
        } catch (Exception e) {
            log.warn("Could not inspect or remove {}", file, e);
        }
    }

    /**
     * Keeps the newest {@code retain-deployments} artifacts per application
     * (plus the current one) and removes older images and static artifacts.
     */
    @Scheduled(cron = "0 17 3 * * *")
    public void cleanup() {
        int retain = settings.current().retainDeployments();
        for (Application app : applications.findAll()) {
            List<Deployment> all = deployments.findByApplication(app.id(), 10_000);
            Set<String> keep = all.stream().limit(retain).map(Deployment::id).collect(Collectors.toSet());
            if (app.currentDeploymentId() != null) keep.add(app.currentDeploymentId());
            for (Deployment d : all) {
                if (keep.contains(d.id()) || !d.status().isTerminal()) continue;
                if (d.imageTag() != null) runtime.removeImage(d.imageTag());
                StorageLayout.deleteRecursively(layout.deploymentDir(app.id(), d.number()));
                deployments.setArtifact(d.id(), null, null);
            }
        }
        // Stale build directories from crashed builds
        Path builds = layout.root().resolve("builds");
        try (var s = Files.list(builds)) {
            Instant cutoff = Instant.now().minus(Duration.ofDays(1));
            s.filter(p -> p.getFileName().toString().startsWith("detect-")).forEach(p -> {
                try {
                    if (Files.getLastModifiedTime(p).toInstant().isBefore(cutoff)) StorageLayout.deleteRecursively(p);
                } catch (java.io.IOException ignored) { }
            });
        } catch (java.io.IOException ignored) { }
        log.info("Cleanup finished");
    }
}
