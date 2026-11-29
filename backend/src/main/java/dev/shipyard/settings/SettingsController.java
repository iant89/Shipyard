package dev.shipyard.settings;

import dev.shipyard.audit.AuditActions;
import dev.shipyard.audit.AuditService;
import dev.shipyard.caddy.CaddyManager;
import dev.shipyard.config.PlatformProperties;
import dev.shipyard.deployments.DeploymentWorker;
import dev.shipyard.events.EventBus;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform settings API. Reading is open to every signed-in user (the add
 * application form needs the defaults); changing settings is restricted to
 * administrators in {@code SecurityConfig}.
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {
    /** Settings that change the generated Caddyfile or the published mDNS names. */
    private static final String[] NETWORKING = {"baseDomain", "platformDomain", "acmeEmail", "mdns"};

    public record SettingsView(PlatformSettings values, PlatformSettings defaults, List<String> overridden, Map<String, Object> environment) {}

    public record CaddyPreview(String current, String proposed) {}

    private final SettingsService settings;
    private final CaddyManager caddy;
    private final DeploymentWorker worker;
    private final AuditService audit;
    private final EventBus events;
    private final PlatformProperties props;

    public SettingsController(SettingsService settings, CaddyManager caddy, DeploymentWorker worker, AuditService audit, EventBus events,
                              PlatformProperties props) {
        this.settings = settings;
        this.caddy = caddy;
        this.worker = worker;
        this.audit = audit;
        this.events = events;
        this.props = props;
    }

    @GetMapping
    SettingsView get() {
        return view();
    }

    /** Partial update; a {@code null} value resets that setting to its environment default. */
    @PatchMapping
    SettingsView update(@RequestBody Map<String, Object> patch) {
        SettingsService.Change change = settings.update(patch);
        if (!change.changed().isEmpty()) {
            audit.record(AuditActions.SETTINGS_UPDATED, "PLATFORM", null, Map.of("settings", String.join(", ", change.changed())));
            events.publish("SettingsUpdated", null, null, Map.of("changed", change.changed()));
        }
        if (change.changedAny(NETWORKING)) caddy.reloadAsync();
        if (change.changedAny("concurrentDeployments")) worker.wake();
        return view();
    }

    /** The Caddyfile before and after a change, so the effect can be reviewed before saving. */
    @PostMapping("/caddy-preview")
    CaddyPreview previewCaddy(@RequestBody Map<String, Object> patch) {
        return new CaddyPreview(caddy.render(), caddy.render(settings.preview(patch)));
    }

    private SettingsView view() {
        // Environment-only settings: shown read-only, because Docker Compose uses them when it starts the containers.
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("https", props.https());
        env.put("publicUrl", props.publicUrlNoSlash());
        env.put("dataDir", props.dataDir());
        env.put("dockerNetwork", props.dockerNetwork());
        env.put("dockerSubnet", props.dockerSubnet());
        env.put("caddyAdminUrl", props.caddyAdminUrl());
        env.put("platformUpstream", props.platformUpstream());
        env.put("httpPort", props.httpPort());
        return new SettingsView(settings.current(), settings.defaults(), settings.overridden(), env);
    }
}
