package dev.shipyard.networking;

import static dev.shipyard.testing.MockMdnsProvider.iface;
import static org.assertj.core.api.Assertions.assertThat;

import dev.shipyard.events.EventTypes;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NetworkInterfaceServiceTest {
    @TempDir Path dir;

    @Test
    void picksTheDefaultRouteLanInterfaceAndNeverAssumesEth0() {
        List<NetworkInterfaceInfo> all = List.of(iface("lo", 1, "127.0.0.1/8", false, "LOOPBACK"),
                iface("docker0", 2, "172.17.0.1/16", false, "DOCKER"),
                iface("wg0", 3, "10.8.0.2/24", false, "VPN"),
                iface("enp4s0", 4, "192.168.50.2/24", false, "ETHERNET"),
                iface("enp3s0", 5, "10.251.2.10/24", true, "ETHERNET"));
        NetworkInterfaceInfo chosen = NetworkInterfaceService.choose(all, null, true, new ArrayList<>());
        assertThat(chosen.name()).isEqualTo("enp3s0");
    }

    @Test
    void ignoresDockerAndVpnInterfacesUnlessConfigured() {
        List<NetworkInterfaceInfo> all = List.of(iface("docker0", 2, "172.17.0.1/16", true, "DOCKER"), iface("wg0", 3, "10.8.0.2/24", false, "VPN"),
                iface("eno1", 4, "192.168.1.20/24", false, "ETHERNET"));
        assertThat(NetworkInterfaceService.choose(all, null, true, new ArrayList<>()).name()).isEqualTo("eno1");
        // An explicit choice wins, even a VPN interface.
        assertThat(NetworkInterfaceService.choose(all, "wg0", true, new ArrayList<>()).name()).isEqualTo("wg0");
        List<String> warnings = new ArrayList<>();
        assertThat(NetworkInterfaceService.choose(all, "enp9s0", true, warnings).name()).isEqualTo("eno1");
        assertThat(warnings).anyMatch(w -> w.contains("does not exist"));
    }

    @Test
    void prefersAPrivateLanOverAPublicWanDefaultRoute() {
        List<NetworkInterfaceInfo> all = List.of(iface("enp1s0", 1, "203.0.113.7/24", true, "ETHERNET"), iface("enp2s0", 2, "10.0.0.2/24", false, "ETHERNET"));
        assertThat(NetworkInterfaceService.choose(all, null, true, new ArrayList<>()).name()).isEqualTo("enp2s0");
    }

    @Test
    void usesTheAgentsHostViewAndFallsBackToTheConfiguredAddressInsideAContainer() {
        NetworkingFixture f = new NetworkingFixture(dir);
        NetworkInterfaceService.Snapshot s = f.interfaces.detectInterfaces();
        assertThat(s.source()).isEqualTo("agent");
        assertThat(s.preferred().name()).isEqualTo("enp3s0");
        assertThat(s.primaryAddress()).isEqualTo("10.251.2.10");

        // Agent down, Shipyard in a container: its own interfaces are never used for DNS.
        f.mdnsProvider.running = false;
        NetworkInterfaceService contained = new NetworkInterfaceService(f.mdnsProvider, f.settings, f.events,
                () -> List.of(iface("eth0", 9, "172.30.0.5/22", true, "ETHERNET")), true);
        assertThat(contained.detectInterfaces().primaryAddress()).isNull();
        assertThat(contained.detectInterfaces().warnings()).isNotEmpty();
        f.settings.update(new NetworkSettingsService.Patch(null, null, "10.251.2.10", null, null, null, null, null, null, null, null, null, null, null));
        assertThat(contained.detectInterfaces().primaryAddress()).isEqualTo("10.251.2.10");
        assertThat(contained.detectInterfaces().addressSource()).isEqualTo("configured");
    }

    @Test
    void reportsAddressChangesOnceWithInterfaceAndBothAddresses() {
        NetworkingFixture f = new NetworkingFixture(dir);
        List<NetworkInterfaceService.AddressChange> seen = new ArrayList<>();
        f.interfaces.addListener(seen::add);
        assertThat(f.interfaces.monitorChanges()).isNull(); // first look only records
        assertThat(f.interfaces.monitorChanges()).isNull();
        f.mdnsProvider.setAddress("enp3s0", "10.251.2.25/24");
        NetworkInterfaceService.AddressChange c = f.interfaces.monitorChanges();
        assertThat(c).isEqualTo(new NetworkInterfaceService.AddressChange("enp3s0", "10.251.2.10", "10.251.2.25", "enp3s0"));
        assertThat(f.interfaces.monitorChanges()).isNull();
        assertThat(seen).containsExactly(c);
        assertThat(f.events(EventTypes.IP_ADDRESS_CHANGED)).isEqualTo(1);
        var payload = f.published.stream().filter(e -> e.type().equals(EventTypes.IP_ADDRESS_CHANGED)).findFirst().orElseThrow().data();
        assertThat(payload).containsEntry("interface", "enp3s0").containsEntry("oldAddress", "10.251.2.10").containsEntry("newAddress", "10.251.2.25");
    }
}
