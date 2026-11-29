package dev.shipyard.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.shipyard.dns.DnsProvider;
import dev.shipyard.dns.DnsProviders;
import dev.shipyard.networking.MdnsProvider;
import dev.shipyard.proxy.ReverseProxyProvider;
import dev.shipyard.runtime.ContainerRuntime;
import dev.shipyard.testing.MockDnsProvider;
import dev.shipyard.testing.MockMdnsProvider;
import dev.shipyard.testing.MockReverseProxyProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The real deployment pipeline and networking API with mock mDNS, DNS and reverse proxy:
 * deploy → hostname → DNS record → proxy route → READY, then remove → route and record gone.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NetworkingIntegrationTest {
    static Path dataDir;
    static Path repo;
    static MockHttpSession session;
    static String appId;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired MockDnsProvider dns;
    @Autowired MockReverseProxyProvider proxy;
    @MockitoBean ContainerRuntime runtime;

    @TestConfiguration
    static class Mocks {
        @Bean MockDnsProvider mockDnsProvider() { return new MockDnsProvider(); }
        @Bean MockReverseProxyProvider mockReverseProxyProvider() { return new MockReverseProxyProvider(); }

        @Bean @Primary
        DnsProviders testDnsProviders(MockDnsProvider dns) {
            return new DnsProviders() {
                @Override public DnsProvider current() { return dns; }
                @Override public DnsProvider forName(String name) { return dns; }
            };
        }

        @Bean @Primary ReverseProxyProvider testReverseProxy(MockReverseProxyProvider p) { return p; }
        @Bean @Primary MdnsProvider testMdns() { return new MockMdnsProvider(); }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        dataDir = Files.createTempDirectory("shipyard-net-it");
        repo = Files.createTempDirectory("shipyard-net-repo");
        run("git", "-C", repo.toString(), "init", "-q", "-b", "main");
        Files.writeString(repo.resolve("index.html"), "<h1>grafana</h1>");
        run("git", "-C", repo.toString(), "add", ".");
        run("git", "-C", repo.toString(), "-c", "user.email=t@example.com", "-c", "user.name=T", "commit", "-q", "-m", "first");
        r.add("shipyard.data-dir", () -> dataDir.toString());
        r.add("shipyard.allow-local-repositories", () -> "true");
        r.add("shipyard.http-port", () -> "80");
        // The test drives reconciliation itself.
        r.add("shipyard.network.address-check-seconds", () -> "0");
        r.add("shipyard.network.dns-check-seconds", () -> "0");
        r.add("shipyard.network.proxy-check-seconds", () -> "0");
    }

    static void run(String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor(30, TimeUnit.SECONDS);
        if (p.exitValue() != 0) throw new IllegalStateException(out);
    }

    JsonNode json(MvcResult r) throws Exception {
        return mapper.readTree(r.getResponse().getContentAsString());
    }

    @Test
    @Order(1)
    void exposesTheServerIdentityAndNetworkingStatus() throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"correct-horse-battery\"}")).andExpect(status().isOk()).andReturn();
        session = (MockHttpSession) r.getRequest().getSession(false);
        mvc.perform(get("/api/network")).andExpect(status().isUnauthorized());

        JsonNode id = json(mvc.perform(get("/api/network/identity").session(session)).andExpect(status().isOk()).andReturn());
        assertThat(id.path("hostname").asText()).isEqualTo("saturn");
        assertThat(id.path("mdnsHostname").asText()).isEqualTo("saturn.local");
        assertThat(id.path("fqdn").asText()).isEqualTo("saturn.home.arpa");
        assertThat(id.path("primaryAddress").asText()).isEqualTo("10.251.2.10");
        assertThat(id.path("lanInterface").asText()).isEqualTo("enp3s0");
        assertThat(id.path("id").asText()).hasSize(36);

        JsonNode st = json(mvc.perform(get("/api/network").session(session)).andExpect(status().isOk()).andReturn());
        assertThat(st.path("components").path("mdns").path("health").asText()).isEqualTo("HEALTHY");
        assertThat(st.path("settings").path("dnsDomain").asText()).isEqualTo("home.arpa");
        mvc.perform(get("/api/network/interfaces").session(session)).andExpect(jsonPath("$.preferred.name").value("enp3s0"));
        mvc.perform(post("/api/network/dns/test").session(session).with(csrf())).andExpect(jsonPath("$.ok").value(true));
    }

    @Test
    @Order(2)
    void validatesSettingsAndNeverReturnsThePiHolePassword() throws Exception {
        mvc.perform(put("/api/network/settings").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"dnsDomain\":\"home.local\"}")).andExpect(status().isBadRequest());
        mvc.perform(put("/api/network/identity").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"hostname\":\"Bad_Name\"}")).andExpect(status().isBadRequest());
        String body = mvc.perform(put("/api/network/settings").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"piholeUrl\":\"http://pi.hole\",\"piholePassword\":\"super-secret-pihole\"}")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("super-secret-pihole").contains("\"piholePasswordSet\":true");
        assertThat(mvc.perform(get("/api/network").session(session)).andReturn().getResponse().getContentAsString()).doesNotContain("super-secret-pihole");
        assertThat(mvc.perform(get("/api/activity").session(session)).andReturn().getResponse().getContentAsString()).doesNotContain("super-secret-pihole");
    }

    @Test
    @Order(3)
    void aDeploymentGetsAHostnameDnsRecordAndProxyRoute() throws Exception {
        String body = mapper.writeValueAsString(Map.of("name", "Grafana", "repository", "file://" + repo, "branch", "main", "deployNow", true));
        JsonNode app = json(mvc.perform(post("/api/applications").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn());
        appId = app.path("summary").path("id").asText();
        JsonNode net = awaitNetwork("READY");
        assertThat(net.path("hostname").asText()).isEqualTo("grafana.saturn.home.arpa");
        assertThat(net.path("dnsStatus").asText()).isEqualTo("ACTIVE");
        assertThat(net.path("proxyStatus").asText()).isEqualTo("ACTIVE");
        assertThat(net.path("url").asText()).isEqualTo("http://grafana.saturn.home.arpa");

        assertThat(dns.resolve("grafana.saturn.home.arpa")).contains("10.251.2.10");
        assertThat(proxy.live).containsKey("grafana.saturn.home.arpa");
        assertThat(proxy.live.get("grafana.saturn.home.arpa").protocol()).isEqualTo("static");

        JsonNode detail = json(mvc.perform(get("/api/applications/" + appId).session(session)).andReturn());
        assertThat(detail.path("network").path("state").asText()).isEqualTo("READY");
        assertThat(detail.path("summary").path("urls").toString()).contains("http://grafana.saturn.home.arpa");
        String log = mvc.perform(get("/api/applications/" + appId + "/deployments/" + detail.path("summary").path("currentDeployment").path("id").asText()
                + "/logs").session(session)).andReturn().getResponse().getContentAsString();
        assertThat(log).contains("Local network: READY");

        JsonNode records = json(mvc.perform(get("/api/network/dns/records").session(session)).andReturn());
        assertThat(records.toString()).contains("grafana.saturn.home.arpa").contains("\"application\":\"Grafana\"");
        mvc.perform(get("/api/network/proxy").session(session)).andExpect(jsonPath("$.routes[0].hostname").value("grafana.saturn.home.arpa"));
        mvc.perform(post("/api/applications/" + appId + "/network/test").session(session).with(csrf())).andExpect(jsonPath("$.state").value("READY"));
    }

    @Test
    @Order(4)
    void aCustomHostnameIsCheckedAndApplied() throws Exception {
        dns.foreign("taken.home.arpa", "10.0.0.7");
        mvc.perform(post("/api/network/dns/reconcile").session(session).with(csrf())).andExpect(status().isOk());
        JsonNode check = json(mvc.perform(post("/api/applications/" + appId + "/network/check").session(session).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"hostname\":\"taken.home.arpa\"}")).andReturn());
        assertThat(check.path("available").asBoolean()).isFalse();
        mvc.perform(put("/api/applications/" + appId + "/network").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"hostname\":\"taken.home.arpa\"}")).andExpect(status().isConflict());

        mvc.perform(put("/api/applications/" + appId + "/network").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"hostname\":\"dashboards.home.arpa\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("READY"))
                .andExpect(jsonPath("$.custom").value(true));
        assertThat(dns.resolve("dashboards.home.arpa")).contains("10.251.2.10");
        assertThat(dns.resolve("grafana.saturn.home.arpa")).isEmpty();
        assertThat(proxy.live).containsKey("dashboards.home.arpa").doesNotContainKey("grafana.saturn.home.arpa");
    }

    @Test
    @Order(5)
    void removingTheApplicationRemovesItsRouteAndRecordButNothingElse() throws Exception {
        mvc.perform(delete("/api/applications/" + appId).session(session).with(csrf())).andExpect(status().isNoContent());
        assertThat(proxy.live).doesNotContainKey("dashboards.home.arpa");
        assertThat(dns.resolve("dashboards.home.arpa")).isEmpty();
        assertThat(dns.resolve("taken.home.arpa")).contains("10.0.0.7");
        assertThat(dns.resolve("saturn.home.arpa")).contains("10.251.2.10");
        mvc.perform(post("/api/network/reconcile").session(session).with(csrf())).andExpect(status().isOk());
        assertThat(dns.records).extracting(DnsProvider.Record::hostname)
                .containsExactlyInAnyOrder("saturn.home.arpa", "shipyard.saturn.home.arpa", "taken.home.arpa");
    }

    private JsonNode awaitNetwork(String state) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = json(mvc.perform(get("/api/applications/" + appId + "/network").session(session)).andReturn());
            if (state.equals(last.path("state").asText())) return last;
            Thread.sleep(200);
        }
        throw new AssertionError("Network state did not reach " + state + ": " + last);
    }
}
