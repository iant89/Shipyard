package dev.shipyard.networking;

import dev.shipyard.common.BadRequestException;
import dev.shipyard.security.SecretCipher;
import dev.shipyard.storage.StorageLayout;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Reads and saves {@link NetworkSettings} in {@code platform_settings} (keys {@code network.*}).
 * Unset keys fall back to {@link NetworkProperties} (environment variables).
 */
@Service
public class NetworkSettingsService {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    /** A partial update; null fields are left unchanged. An empty string clears an optional value. */
    public record Patch(String dnsDomain, String lanInterface, String lanAddress, String dnsProvider, String piholeUrl,
                        String piholePassword, Boolean clearPiholePassword, String dnsmasqHostsFile, Boolean automaticDns,
                        Boolean automaticMdns, Boolean automaticDiscovery, Boolean applicationHostnames, Boolean managementHostname,
                        Integer discoveryOfflineSeconds) {}

    private static final String PREFIX = "network.";
    private static final String SECRET = PREFIX + "pihole.secret";
    public static final List<String> PROVIDERS = List.of(NetworkSettings.MANUAL, NetworkSettings.PIHOLE, NetworkSettings.DNSMASQ);

    private final JdbcTemplate jdbc;
    private final NetworkProperties defaults;
    private final SecretCipher cipher;
    private final StorageLayout layout;
    private volatile NetworkSettings cached;

    public NetworkSettingsService(JdbcTemplate jdbc, NetworkProperties defaults, SecretCipher cipher, StorageLayout layout) {
        this.jdbc = jdbc;
        this.defaults = defaults;
        this.cipher = cipher;
        this.layout = layout;
    }

    public NetworkSettings get() {
        NetworkSettings c = cached;
        if (c != null) return c;
        Map<String, String> v = load();
        c = new NetworkSettings(
                v.getOrDefault("dnsDomain", defaults.dnsDomain()),
                blankToNull(v.getOrDefault("lanInterface", defaults.lanInterface())),
                blankToNull(v.getOrDefault("lanAddress", defaults.lanAddress())),
                v.getOrDefault("dnsProvider", defaults.dnsProvider()).toLowerCase(Locale.ROOT),
                blankToNull(v.getOrDefault("piholeUrl", defaults.piholeUrl())),
                v.containsKey("pihole.secret") || (defaults.piholePassword() != null && !defaults.piholePassword().isBlank()),
                v.getOrDefault("dnsmasqHostsFile", defaults.dnsmasqHostsFile() == null || defaults.dnsmasqHostsFile().isBlank()
                        ? layout.root().resolve("dns").resolve("shipyard.hosts").toString() : defaults.dnsmasqHostsFile()),
                bool(v, "automaticDns", true),
                bool(v, "automaticMdns", true),
                bool(v, "automaticDiscovery", true),
                bool(v, "applicationHostnames", true),
                bool(v, "managementHostname", true),
                Integer.parseInt(v.getOrDefault("discoveryOfflineSeconds", String.valueOf(defaults.discoveryOfflineSeconds()))));
        cached = c;
        return c;
    }

    /** The Pi-hole password or API token, decrypted; null when none is configured. Never returned by the API. */
    public String piholeSecret() {
        String enc = load().get("pihole.secret");
        if (enc != null) return cipher.decrypt(enc);
        return defaults.piholePassword() == null || defaults.piholePassword().isBlank() ? null : defaults.piholePassword();
    }

    public NetworkSettings update(Patch p) {
        lock.lock();
        try {
            Map<String, String> set = new HashMap<>();
            if (p.dnsDomain() != null) set.put("dnsDomain", Hostnames.domain(p.dnsDomain()));
            if (p.lanInterface() != null) {
                String i = p.lanInterface().strip();
                if (!i.isEmpty() && !i.matches("[A-Za-z0-9._:@-]{1,32}")) throw new BadRequestException("Invalid interface name: " + p.lanInterface());
                set.put("lanInterface", i);
            }
            if (p.lanAddress() != null) {
                String a = p.lanAddress().strip();
                if (!a.isEmpty() && !isIpv4(a)) throw new BadRequestException("LAN address must be an IPv4 address such as 10.251.2.10");
                set.put("lanAddress", a);
            }
            if (p.dnsProvider() != null) {
                String d = p.dnsProvider().strip().toLowerCase(Locale.ROOT);
                if (!PROVIDERS.contains(d)) throw new BadRequestException("DNS provider must be one of " + PROVIDERS);
                set.put("dnsProvider", d);
            }
            if (p.piholeUrl() != null) {
                String u = p.piholeUrl().strip().replaceAll("/+$", "");
                if (!u.isEmpty()) {
                    try {
                        URI uri = URI.create(u);
                        if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme()) || uri.getHost() == null) throw new IllegalArgumentException();
                    } catch (IllegalArgumentException e) {
                        throw new BadRequestException("Pi-hole URL must be an http(s) URL such as http://pi.hole");
                    }
                }
                set.put("piholeUrl", u);
            }
            if (p.dnsmasqHostsFile() != null) {
                String f = p.dnsmasqHostsFile().strip();
                if (!f.isEmpty() && (!f.startsWith("/") || f.contains(".."))) throw new BadRequestException("Hosts file must be an absolute path");
                set.put("dnsmasqHostsFile", f);
            }
            if (p.automaticDns() != null) set.put("automaticDns", p.automaticDns().toString());
            if (p.automaticMdns() != null) set.put("automaticMdns", p.automaticMdns().toString());
            if (p.automaticDiscovery() != null) set.put("automaticDiscovery", p.automaticDiscovery().toString());
            if (p.applicationHostnames() != null) set.put("applicationHostnames", p.applicationHostnames().toString());
            if (p.managementHostname() != null) set.put("managementHostname", p.managementHostname().toString());
            if (p.discoveryOfflineSeconds() != null) {
                if (p.discoveryOfflineSeconds() < 30 || p.discoveryOfflineSeconds() > 86_400) {
                    throw new BadRequestException("Offline timeout must be between 30 seconds and one day");
                }
                set.put("discoveryOfflineSeconds", p.discoveryOfflineSeconds().toString());
            }
            set.forEach(this::write);
            if (Boolean.TRUE.equals(p.clearPiholePassword())) jdbc.update("DELETE FROM platform_settings WHERE key = ?", SECRET);
            if (p.piholePassword() != null && !p.piholePassword().isBlank()) write("pihole.secret", cipher.encrypt(p.piholePassword()));
            cached = null;
            return get();
        } finally {
            lock.unlock();
        }
    }

    private void write(String key, String value) {
        jdbc.update("INSERT INTO platform_settings(key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
                PREFIX + key, value);
    }

    private Map<String, String> load() {
        Map<String, String> m = new HashMap<>();
        jdbc.query("SELECT key, value FROM platform_settings WHERE key LIKE 'network.%'",
                rs -> { m.put(rs.getString("key").substring(PREFIX.length()), rs.getString("value")); });
        return m;
    }

    private static boolean bool(Map<String, String> v, String key, boolean def) {
        String s = v.get(key);
        return s == null ? def : Boolean.parseBoolean(s);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    public static boolean isIpv4(String s) {
        if (s == null || !s.matches("\\d{1,3}(\\.\\d{1,3}){3}")) return false;
        for (String part : s.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }
}
