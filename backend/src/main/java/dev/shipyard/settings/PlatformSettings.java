package dev.shipyard.settings;

import dev.shipyard.common.BadRequestException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Platform settings that can be changed at runtime from the Settings page.
 * Each one starts from its SHIPYARD_* environment variable (or built-in
 * default) and is overridden once saved; see {@link SettingsService}.
 * Settings tied to how the containers are started (HTTPS, data directory,
 * Docker network, Caddy admin URL) stay environment-only.
 */
public record PlatformSettings(
        // Networking (Caddy)
        /** Every application is also served at {slug}.{baseDomain}; blank disables. */
        String baseDomain,
        /** Hostname Caddy routes to the Shipyard UI; blank disables. */
        String platformDomain,
        /** Email Caddy registers with the ACME CA (used only with HTTPS). */
        String acmeEmail,
        /** Publish running applications' .local hostnames with mDNS. */
        boolean mdns,

        // Deployments
        /** Applications that may build and deploy at the same time. */
        int concurrentDeployments,
        /** Deployments per application whose images and artifacts are kept for rollback. */
        int retainDeployments,
        /** Restarts within 10 minutes after which an application counts as crashed. */
        int crashRestartThreshold,
        /** Allow file:// repositories on the host. */
        boolean allowLocalRepositories,

        // Defaults for new applications
        boolean defaultAutoDeploy,
        boolean defaultAutoUpdate,
        boolean defaultAutoRollback,
        boolean defaultCancelStaleBuilds,
        boolean defaultDeployOnCreate,
        String defaultHealthCheckType,
        int defaultHealthCheckTimeoutSeconds,
        String defaultRestartPolicy,
        double defaultCpuLimit,
        int defaultMemoryLimitMb,

        // Limits for every application
        double maxCpuLimit,
        int maxMemoryLimitMb
) {
    public static final Set<String> HEALTH_CHECK_TYPES = Set.of("HTTP", "TCP", "PROCESS", "NONE");
    public static final Set<String> RESTART_POLICIES = Set.of("unless-stopped", "always", "on-failure", "no");

    private static final Pattern HOSTNAME = Pattern.compile("(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");

    public PlatformSettings {
        baseDomain = normalizeHost(baseDomain);
        platformDomain = normalizeHost(platformDomain);
        acmeEmail = acmeEmail == null ? "" : acmeEmail.strip();
        defaultHealthCheckType = defaultHealthCheckType == null ? "HTTP" : defaultHealthCheckType.strip().toUpperCase(Locale.ROOT);
        defaultRestartPolicy = defaultRestartPolicy == null ? "unless-stopped" : defaultRestartPolicy.strip().toLowerCase(Locale.ROOT);
    }

    /** Rejects values the platform cannot run with; messages name the field as the UI labels it. */
    public PlatformSettings validate() {
        if (!baseDomain.isEmpty() && !HOSTNAME.matcher(baseDomain).matches()) throw new BadRequestException("Base domain is not a valid hostname");
        if (!platformDomain.isEmpty() && !HOSTNAME.matcher(platformDomain).matches()) throw new BadRequestException("Platform domain is not a valid hostname");
        if (!acmeEmail.isEmpty() && !EMAIL.matcher(acmeEmail).matches()) throw new BadRequestException("ACME email is not a valid email address");
        range("Concurrent deployments", concurrentDeployments, 1, 32);
        range("Deployments to keep", retainDeployments, 1, 500);
        range("Crash threshold", crashRestartThreshold, 1, 100);
        if (!HEALTH_CHECK_TYPES.contains(defaultHealthCheckType)) throw new BadRequestException("Health check must be one of " + HEALTH_CHECK_TYPES);
        range("Health check timeout", defaultHealthCheckTimeoutSeconds, 5, 900);
        if (!RESTART_POLICIES.contains(defaultRestartPolicy)) throw new BadRequestException("Restart policy must be one of " + RESTART_POLICIES);
        if (maxCpuLimit <= 0 || maxCpuLimit > 64) throw new BadRequestException("Maximum CPU must be between 0 and 64 cores");
        range("Maximum memory", maxMemoryLimitMb, 32, 262_144);
        if (defaultCpuLimit <= 0 || defaultCpuLimit > maxCpuLimit) throw new BadRequestException("Default CPU must be more than 0 and at most the maximum (" + maxCpuLimit + " cores)");
        if (defaultMemoryLimitMb < 32 || defaultMemoryLimitMb > maxMemoryLimitMb) throw new BadRequestException("Default memory must be at least 32 MB and at most the maximum (" + maxMemoryLimitMb + " MB)");
        return this;
    }

    public boolean hasBaseDomain() {
        return !baseDomain.isEmpty();
    }

    private static void range(String label, int value, int min, int max) {
        if (value < min || value > max) throw new BadRequestException(label + " must be between " + min + " and " + max);
    }

    private static String normalizeHost(String host) {
        if (host == null) return "";
        String h = host.strip().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        return h;
    }
}
