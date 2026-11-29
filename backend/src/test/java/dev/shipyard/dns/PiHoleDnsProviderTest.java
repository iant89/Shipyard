package dev.shipyard.dns;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Against a fake Pi-hole: v6 REST API (session login, /api/config/dns/hosts) and the v5 api.php. */
class PiHoleDnsProviderTest {
    private HttpServer server;
    private final List<String> hosts = new CopyOnWriteArrayList<>(List.of("10.0.0.50 printer.home.arpa"));
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private String v6() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/auth", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (ex.getRequestMethod().equals("POST") && body.contains("\"correct-horse\"")) {
                send(ex, 200, "{\"session\":{\"valid\":true,\"sid\":\"SID123\",\"validity\":1800}}");
            } else {
                send(ex, 401, "{\"session\":{\"valid\":false,\"sid\":null}}");
            }
        });
        server.createContext("/api/config/dns/hosts", ex -> {
            if (!"SID123".equals(ex.getRequestHeaders().getFirst("X-FTL-SID"))) { send(ex, 401, "{}"); return; }
            String path = ex.getRequestURI().getRawPath();
            requests.add(ex.getRequestMethod() + " " + path);
            String entry = path.length() > "/api/config/dns/hosts/".length()
                    ? URLDecoder.decode(path.substring("/api/config/dns/hosts/".length()), StandardCharsets.UTF_8) : null;
            switch (ex.getRequestMethod()) {
                case "GET" -> send(ex, 200, "{\"config\":{\"dns\":{\"hosts\":[" + String.join(",", hosts.stream().map(h -> "\"" + h + "\"").toList()) + "]}}}");
                case "PUT" -> { hosts.add(entry); send(ex, 201, "{}"); }
                case "DELETE" -> { hosts.remove(entry); send(ex, 204, null); }
                default -> send(ex, 405, "{}");
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void managesLocalDnsRecordsThroughTheV6Api() throws Exception {
        PiHoleDnsProvider p = new PiHoleDnsProvider(v6() + "/admin/", "correct-horse");
        assertThat(p.testConnection().ok()).isTrue();
        assertThat(p.version()).isEqualTo(6);
        assertThat(p.listRecords()).containsExactly(new DnsProvider.Record("printer.home.arpa", "A", "10.0.0.50", 0));

        p.createRecord(new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.10", 300));
        assertThat(hosts).contains("10.251.2.10 grafana.saturn.home.arpa");
        assertThat(requests).contains("PUT /api/config/dns/hosts/10.251.2.10%20grafana.saturn.home.arpa");

        p.updateRecord(new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.10", 300),
                new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.20", 300));
        assertThat(hosts).contains("10.251.2.20 grafana.saturn.home.arpa").doesNotContain("10.251.2.10 grafana.saturn.home.arpa");
        p.deleteRecord(new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.20", 0));
        assertThat(hosts).containsExactly("10.0.0.50 printer.home.arpa");
    }

    @Test
    void aWrongPasswordFailsWithoutRevealingIt() throws Exception {
        PiHoleDnsProvider p = new PiHoleDnsProvider(v6(), "wrong-password-xyz");
        DnsProvider.ConnectionResult r = p.testConnection();
        assertThat(r.ok()).isFalse();
        assertThat(r.message()).contains("login failed").doesNotContain("wrong-password-xyz");
    }

    @Test
    void speaksTheV5Api() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/auth", ex -> send(ex, 404, "not found"));
        server.createContext("/admin/api.php", ex -> {
            String q = URLDecoder.decode(ex.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
            if (!q.contains("auth=token-1")) { send(ex, 200, "[]"); return; }
            if (q.contains("action=get")) send(ex, 200, "{\"data\":[[\"printer.home.arpa\",\"10.0.0.50\"]]}");
            else send(ex, 200, "{\"success\":true,\"message\":\"\"}");
            requests.add(q.replaceAll("&auth=.*", ""));
        });
        server.start();
        PiHoleDnsProvider p = new PiHoleDnsProvider("http://127.0.0.1:" + server.getAddress().getPort(), "token-1");
        assertThat(p.version()).isEqualTo(5);
        assertThat(p.listRecords()).containsExactly(new DnsProvider.Record("printer.home.arpa", "A", "10.0.0.50", 0));
        p.createRecord(new DnsProvider.Record("grafana.saturn.home.arpa", "A", "10.251.2.10", 300));
        assertThat(requests).anyMatch(r -> r.contains("action=add&ip=10.251.2.10&domain=grafana.saturn.home.arpa"));
    }

    @Test
    void anUnreachablePiHoleIsAProviderError() {
        PiHoleDnsProvider p = new PiHoleDnsProvider("http://127.0.0.1:1", "x");
        assertThatThrownBy(p::listRecords).isInstanceOf(DnsProviderException.class).hasMessageContaining("Could not reach Pi-hole");
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) ex.getResponseBody().write(b);
        ex.close();
    }
}
