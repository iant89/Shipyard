package dev.shipyard.mdns;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The agent's DNS-SD side: advertising _shipyard._tcp, browsing for other servers, and its config/route parsing. */
class MdnsAgentDnsSdTest {
    @TempDir Path dir;

    static MdnsResponder.AgentConfig config() throws Exception {
        return MdnsResponder.AgentConfig.parse(new ObjectMapper().readTree("""
                {"enabled":true,"hostname":"saturn","interfaces":["enp3s0"],"serverId":"sid-1",
                 "services":[{"instance":"Shipyard on saturn","type":"_shipyard._tcp","port":443,
                              "txt":["version=1.0.0","serverId=sid-1","protocol=https","api=v1"]}],
                 "browse":["_shipyard._tcp"]}"""));
    }

    @Test
    void parsesTheConfigurationShipyardWrites() throws Exception {
        MdnsResponder.AgentConfig c = config();
        assertThat(c.hostFqdn()).isEqualTo("saturn.local");
        assertThat(c.interfaces()).containsExactly("enp3s0");
        assertThat(c.browse()).containsExactly("_shipyard._tcp.local");
        assertThat(c.services().get(0).fullName()).isEqualTo("Shipyard on saturn._shipyard._tcp.local");
        // An invalid hostname is ignored rather than published.
        assertThat(MdnsResponder.AgentConfig.parse(new ObjectMapper().readTree("{\"hostname\":\"Bad Name\"}")).hostFqdn()).isNull();
    }

    @Test
    void answersServiceBrowsingWithPtrSrvTxtAndTheHostAddress() throws Exception {
        MdnsResponder agent = new MdnsResponder(dir, null);
        agent.configure(config(), Set.of("devstick.local"), "PUBLISHED");
        Inet4Address lan = (Inet4Address) InetAddress.getByName("10.251.2.10");

        MdnsResponder.Reply r = agent.answer(List.of(new MdnsResponder.Question("_shipyard._tcp.local", MdnsResponder.TYPE_PTR, false)), List.of(lan));
        assertThat(r.answers()).singleElement().satisfies(a -> {
            assertThat(a.type()).isEqualTo(MdnsResponder.TYPE_PTR);
            assertThat(a.target()).isEqualTo("Shipyard on saturn._shipyard._tcp.local");
        });
        assertThat(r.additionals()).extracting(MdnsResponder.Rr::type)
                .containsExactlyInAnyOrder(MdnsResponder.TYPE_SRV, MdnsResponder.TYPE_TXT, MdnsResponder.TYPE_A);

        // Round trip through the wire format, as another Shipyard would see it.
        byte[] wire = MdnsResponder.message(0, List.of(), r.answers(), r.additionals());
        MdnsResponder.Message m = MdnsResponder.Message.parse(wire, wire.length);
        assertThat(m.response()).isTrue();
        MdnsResponder.Rr srv = m.records().stream().filter(x -> x.type() == MdnsResponder.TYPE_SRV).findFirst().orElseThrow();
        assertThat(srv.port()).isEqualTo(443);
        assertThat(srv.target()).isEqualTo("saturn.local");
        MdnsResponder.Rr txt = m.records().stream().filter(x -> x.type() == MdnsResponder.TYPE_TXT).findFirst().orElseThrow();
        assertThat(txt.strings()).contains("serverId=sid-1", "api=v1");
        assertThat(m.records().stream().filter(x -> x.type() == MdnsResponder.TYPE_A).findFirst().orElseThrow().address()).isEqualTo("10.251.2.10");

        // The server's own name and the application names answer A queries; others do not.
        assertThat(agent.answer(List.of(new MdnsResponder.Question("saturn.local", 1, false)), List.of(lan)).answers()).hasSize(1);
        assertThat(agent.answer(List.of(new MdnsResponder.Question("devstick.local", 1, false)), List.of(lan)).answers()).hasSize(1);
        assertThat(agent.answer(List.of(new MdnsResponder.Question("other.local", 1, false)), List.of(lan)).answers()).isEmpty();
        // Service type enumeration
        assertThat(agent.answer(List.of(new MdnsResponder.Question(MdnsResponder.SERVICES, MdnsResponder.TYPE_PTR, false)), List.of(lan)).answers())
                .extracting(MdnsResponder.Rr::target).containsExactly("_shipyard._tcp.local");
    }

    @Test
    void leavesAHostnameOwnedBySomeoneElseUnanswered() throws Exception {
        MdnsResponder agent = new MdnsResponder(dir, null);
        agent.configure(config(), Set.of(), "SYSTEM"); // Avahi publishes saturn.local already
        Inet4Address lan = (Inet4Address) InetAddress.getByName("10.251.2.10");
        assertThat(agent.answer(List.of(new MdnsResponder.Question("saturn.local", 1, false)), List.of(lan)).answers()).isEmpty();
        // The service is still advertised.
        assertThat(agent.answer(List.of(new MdnsResponder.Question("_shipyard._tcp.local", MdnsResponder.TYPE_PTR, false)), List.of(lan)).answers()).hasSize(1);
    }

    @Test
    void learnsOtherServersFromResponses() throws Exception {
        MdnsResponder jupiter = new MdnsResponder(dir.resolve("j"), null);
        jupiter.configure(MdnsResponder.AgentConfig.parse(new ObjectMapper().readTree("""
                {"hostname":"jupiter","services":[{"instance":"Shipyard on jupiter","type":"_shipyard._tcp","port":8080,
                 "txt":["serverId=sid-2","version=1.0.0"]}]}""")), Set.of(), "PUBLISHED");
        Inet4Address addr = (Inet4Address) InetAddress.getByName("10.251.2.20");
        MdnsResponder.Reply r = jupiter.answer(List.of(new MdnsResponder.Question("_shipyard._tcp.local", MdnsResponder.TYPE_PTR, false)), List.of(addr));
        byte[] wire = MdnsResponder.message(0, List.of(), r.answers(), r.additionals());

        MdnsResponder saturn = new MdnsResponder(dir, null);
        saturn.configure(config(), Set.of(), "PUBLISHED");
        saturn.observe(MdnsResponder.Message.parse(wire, wire.length));

        MdnsResponder.Discovered d = saturn.discovered().get("shipyard on jupiter._shipyard._tcp.local");
        assertThat(d).isNotNull();
        assertThat(d.instance()).isEqualTo("Shipyard on jupiter");
        assertThat(d.host).isEqualTo("jupiter.local");
        assertThat(d.port).isEqualTo(8080);
        assertThat(d.txt).contains("serverId=sid-2");
        assertThat(saturn.hostAddresses().get("jupiter.local")).containsExactly("10.251.2.20");

        // A goodbye (TTL 0) marks it gone.
        byte[] bye = MdnsResponder.message(0, List.of(), MdnsResponder.serviceRecords(jupiter_services(), "jupiter.local", 0), List.of());
        saturn.observe(MdnsResponder.Message.parse(bye, bye.length));
        assertThat(d.goodbye).isTrue();
    }

    private static List<MdnsResponder.Service> jupiter_services() {
        return List.of(new MdnsResponder.Service("Shipyard on jupiter", "_shipyard._tcp", 8080, List.of("serverId=sid-2")));
    }

    @Test
    void findsTheDefaultRouteInterface() throws Exception {
        Path route = Files.writeString(dir.resolve("route"), """
                Iface	Destination	Gateway 	Flags	RefCnt	Use	Metric	Mask		MTU	Window	IRTT
                docker0	000011AC	00000000	0001	0	0	0	0000FFFF	0	0	0
                wlp2s0	00000000	0102FB0A	0003	0	0	600	00000000	0	0	0
                enp3s0	00000000	0102FB0A	0003	0	0	100	00000000	0	0	0
                enp3s0	0002FB0A	00000000	0001	0	0	100	00FFFFFF	0	0	0
                """);
        assertThat(MdnsResponder.defaultRouteInterface(route)).isEqualTo("enp3s0");
        assertThat(MdnsResponder.defaultRouteInterface(dir.resolve("missing"))).isNull();
    }
}
