package dev.shipyard.dns;

import dev.shipyard.networking.NetworkSettings;
import dev.shipyard.networking.NetworkSettingsService;
import java.nio.file.Path;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Builds the provider from Settings → Networking; rebuilt when the provider settings change. */
@Component
public class ConfiguredDnsProviders implements DnsProviders {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private final NetworkSettingsService settings;
    private final StaticDnsProvider manual = new StaticDnsProvider();
    private volatile String key;
    private volatile DnsProvider provider;

    public ConfiguredDnsProviders(NetworkSettingsService settings) {
        this.settings = settings;
    }

    @Override
    public DnsProvider current() {
        lock.lock();
        try {
            NetworkSettings s = settings.get();
            String secret = NetworkSettings.PIHOLE.equals(s.dnsProvider()) ? settings.piholeSecret() : null;
            String k = s.dnsProvider() + "|" + s.piholeUrl() + "|" + Objects.hashCode(secret) + "|" + s.dnsmasqHostsFile();
            if (!k.equals(key) || provider == null) {
                provider = build(s.dnsProvider(), s, secret);
                key = k;
            }
            return provider;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public DnsProvider forName(String name) {
        if (name == null) return null;
        DnsProvider cur = current();
        if (cur.name().equals(name)) return cur;
        NetworkSettings s = settings.get();
        try {
            return build(name, s, NetworkSettings.PIHOLE.equals(name) ? settings.piholeSecret() : null);
        } catch (DnsProviderException e) {
            return null;
        }
    }

    private DnsProvider build(String name, NetworkSettings s, String secret) {
        return switch (name) {
            case NetworkSettings.PIHOLE -> s.piholeUrl() == null ? new UnconfiguredProvider("pihole", "Pi-hole", "Pi-hole URL is not configured")
                    : new PiHoleDnsProvider(s.piholeUrl(), secret);
            case NetworkSettings.DNSMASQ -> new DnsmasqDnsProvider(Path.of(s.dnsmasqHostsFile()));
            default -> manual;
        };
    }

    /** A provider chosen in the settings but missing required configuration: every operation fails clearly. */
    static final class UnconfiguredProvider implements DnsProvider {
        private final String name;
        private final String display;
        private final String reason;

        UnconfiguredProvider(String name, String display, String reason) {
            this.name = name;
            this.display = display;
            this.reason = reason;
        }

        @Override public String name() { return name; }
        @Override public String displayName() { return display; }
        @Override public Record createRecord(Record record) { throw new DnsProviderException(reason); }
        @Override public Record updateRecord(Record existing, Record replacement) { throw new DnsProviderException(reason); }
        @Override public void deleteRecord(Record record) { throw new DnsProviderException(reason); }
        @Override public java.util.List<Record> listRecords() { throw new DnsProviderException(reason); }
        @Override public ConnectionResult testConnection() { return new ConnectionResult(false, reason); }
    }
}
