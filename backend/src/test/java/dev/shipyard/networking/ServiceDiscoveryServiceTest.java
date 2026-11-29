package dev.shipyard.networking;

import static org.assertj.core.api.Assertions.assertThat;

import dev.shipyard.events.EventTypes;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServiceDiscoveryServiceTest {
    @TempDir Path dir;

    static MdnsProvider.ServiceInstance jupiter(long lastSeen, boolean goodbye) {
        return new MdnsProvider.ServiceInstance("Shipyard on jupiter._shipyard._tcp.local", "Shipyard on jupiter", "_shipyard._tcp.local",
                "jupiter.local", 443, Map.of("serverId", "jupiter-id", "version", "1.0.0", "hostname", "jupiter", "protocol", "https", "api", "v1"),
                List.of("10.251.2.20"), lastSeen, goodbye);
    }

    @Test
    void discoversOtherServersButNotItself() {
        NetworkingFixture f = new NetworkingFixture(dir);
        long now = Instant.now().getEpochSecond();
        f.mdnsProvider.seen.add(jupiter(now, false));
        f.mdnsProvider.seen.add(new MdnsProvider.ServiceInstance("Shipyard on saturn._shipyard._tcp.local", "Shipyard on saturn",
                "_shipyard._tcp.local", "saturn.local", 443, Map.of("serverId", f.identity.serverId()), List.of("10.251.2.10"), now, false));

        List<DiscoveredServer> servers = f.discovery.monitorServices();

        assertThat(servers).hasSize(1);
        DiscoveredServer d = servers.get(0);
        assertThat(d.serverId()).isEqualTo("jupiter-id");
        assertThat(d.mdnsHostname()).isEqualTo("jupiter.local");
        assertThat(d.ipAddresses()).containsExactly("10.251.2.20");
        assertThat(d.version()).isEqualTo("1.0.0");
        assertThat(d.status()).isEqualTo("ONLINE");
        assertThat(d.url()).isEqualTo("https://jupiter.local");
        assertThat(f.events(EventTypes.MDNS_SERVICE_ADDED)).isEqualTo(1);
        f.discovery.monitorServices();
        assertThat(f.events(EventTypes.MDNS_SERVICE_ADDED)).isEqualTo(1);
        assertThat(f.discovery.resolveHostname("jupiter.local")).containsExactly("10.251.2.20");
    }

    @Test
    void marksAServerOfflineOnlyAfterTheTimeoutOrAGoodbye() {
        NetworkingFixture f = new NetworkingFixture(dir);
        long now = Instant.now().getEpochSecond();
        f.mdnsProvider.seen.add(jupiter(now - 60, false)); // missed a query or two: still online (timeout 120 s)
        assertThat(f.discovery.monitorServices().get(0).status()).isEqualTo("ONLINE");

        f.mdnsProvider.seen.clear();
        f.mdnsProvider.seen.add(jupiter(now - 121, false));
        assertThat(f.discovery.monitorServices().get(0).status()).isEqualTo("OFFLINE");
        assertThat(f.events(EventTypes.MDNS_SERVICE_REMOVED)).isEqualTo(1);

        f.mdnsProvider.seen.clear();
        f.mdnsProvider.seen.add(jupiter(now, false));
        assertThat(f.discovery.monitorServices().get(0).status()).isEqualTo("ONLINE");
        f.mdnsProvider.seen.clear();
        f.mdnsProvider.seen.add(jupiter(now, true));
        assertThat(f.discovery.monitorServices().get(0).status()).isEqualTo("OFFLINE");
    }

    @Test
    void cannotTellWithoutTheAgent() {
        NetworkingFixture f = new NetworkingFixture(dir);
        f.mdnsProvider.seen.add(jupiter(Instant.now().getEpochSecond(), false));
        f.discovery.monitorServices();
        f.mdnsProvider.running = false;
        assertThat(f.discovery.monitorServices().get(0).status()).isEqualTo("UNKNOWN");
        assertThat(f.discovery.status().health()).isEqualTo(ComponentHealth.DEGRADED);
    }
}
