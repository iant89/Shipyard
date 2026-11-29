package dev.shipyard.dns;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pi-hole "Local DNS records". Pi-hole v6 is driven through its REST API
 * ({@code /api/auth}, {@code /api/config/dns/hosts}); Pi-hole v5 through the legacy
 * {@code /admin/api.php?customdns} endpoint. The version is detected on first use.
 * The password / API token is never logged and never appears in error messages.
 */
public class PiHoleDnsProvider implements DnsProvider {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(PiHoleDnsProvider.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String baseUrl;
    private final String secret;
    private final HttpClient http;
    private volatile Integer version;
    private volatile String sid;

    public PiHoleDnsProvider(String baseUrl, String secret) {
        this(baseUrl, secret, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).proxy(ProxySelector.of(null)).build());
    }

    PiHoleDnsProvider(String baseUrl, String secret, HttpClient http) {
        if (baseUrl == null || baseUrl.isBlank()) throw new DnsProviderException("Pi-hole URL is not configured");
        this.baseUrl = baseUrl.strip().replaceAll("/+$", "").replaceAll("/admin$", "");
        this.secret = secret == null ? "" : secret;
        this.http = http;
    }

    @Override
    public String name() {
        return "pihole";
    }

    @Override
    public String displayName() {
        return "Pi-hole";
    }

    @Override
    public Record createRecord(Record r) {
        if (version() == 6) {
            int status = v6("PUT", "/api/config/dns/hosts/" + pathSegment(r.value() + " " + r.hostname()), null).statusCode();
            if (status != 201 && status != 200 && status != 204) throw new DnsProviderException("Pi-hole refused the record " + r.hostname() + " (HTTP " + status + ")");
        } else {
            v5("add", r);
        }
        return r;
    }

    @Override
    public Record updateRecord(Record existing, Record replacement) {
        // Pi-hole has no in-place update: add the new entry first so the name keeps resolving, then remove the old one.
        if (!existing.value().equals(replacement.value())) {
            createRecord(replacement);
            deleteRecord(existing);
        }
        return replacement;
    }

    @Override
    public void deleteRecord(Record r) {
        if (version() == 6) {
            int status = v6("DELETE", "/api/config/dns/hosts/" + pathSegment(r.value() + " " + r.hostname()), null).statusCode();
            if (status != 204 && status != 200 && status != 404) throw new DnsProviderException("Pi-hole refused to delete " + r.hostname() + " (HTTP " + status + ")");
        } else {
            v5("delete", r);
        }
    }

    @Override
    public List<Record> listRecords() {
        List<Record> out = new ArrayList<>();
        if (version() == 6) {
            HttpResponse<String> res = v6("GET", "/api/config/dns/hosts", null);
            if (res.statusCode() != 200) throw new DnsProviderException("Pi-hole did not list local DNS records (HTTP " + res.statusCode() + ")");
            for (JsonNode line : json(res.body()).path("config").path("dns").path("hosts")) {
                String[] f = line.asText().trim().split("\\s+");
                for (int i = 1; i < f.length; i++) out.add(new Record(f[i], f[0].contains(":") ? "AAAA" : "A", f[0], 0));
            }
        } else {
            JsonNode n = json(get(v5Url("get", null)).body());
            for (JsonNode pair : n.path("data")) {
                if (pair.size() < 2) continue;
                String ip = pair.get(1).asText();
                out.add(new Record(pair.get(0).asText(), ip.contains(":") ? "AAAA" : "A", ip, 0));
            }
        }
        return out;
    }

    @Override
    public ConnectionResult testConnection() {
        try {
            sid = null;
            version = null;
            int v = version();
            int n = listRecords().size();
            return new ConnectionResult(true, "Connected to Pi-hole v" + v + " at " + baseUrl + " (" + n + " local DNS records)");
        } catch (DnsProviderException e) {
            return new ConnectionResult(false, e.getMessage());
        }
    }

    // ------------------------------------------------------------------ Pi-hole v6

    private HttpResponse<String> v6(String method, String path, String body) {
        HttpResponse<String> res = send(method, path, body, true);
        if (res.statusCode() == 401) {
            sid = null;
            res = send(method, path, body, true);
        }
        if (res.statusCode() == 401) throw new DnsProviderException("Pi-hole rejected the password (HTTP 401)");
        return res;
    }

    private HttpResponse<String> send(String method, String path, String body, boolean auth) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(10)).header("Accept", "application/json");
        if (auth) {
            String s = session();
            if (s != null) b.header("X-FTL-SID", s);
        }
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) b.header("Content-Type", "application/json");
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new DnsProviderException("Could not reach Pi-hole at " + baseUrl + ": " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DnsProviderException("Interrupted while talking to Pi-hole");
        }
    }

    private String session() {
        lock.lock();
        try {
            if (sid != null) return sid;
            String body;
            try {
                body = JSON.writeValueAsString(Map.of("password", secret));
            } catch (IOException e) {
                throw new DnsProviderException("Could not encode the Pi-hole login");
            }
            HttpResponse<String> res = send("POST", "/api/auth", body, false);
            JsonNode session = json(res.body()).path("session");
            if (res.statusCode() != 200 || !session.path("valid").asBoolean()) {
                throw new DnsProviderException("Pi-hole login failed (HTTP " + res.statusCode() + "): check the password or app password");
            }
            // No password set on the Pi-hole: valid without a session id.
            sid = session.path("sid").isNull() ? null : session.path("sid").asText(null);
            return sid;
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ Pi-hole v5

    private void v5(String action, Record r) {
        JsonNode n = json(get(v5Url(action, r)).body());
        if (!n.path("success").asBoolean(false)) {
            String msg = n.path("message").asText("");
            // Deleting an entry that is already gone is fine.
            if (action.equals("delete") && msg.toLowerCase().contains("does not exist")) return;
            throw new DnsProviderException("Pi-hole refused to " + action + " " + r.hostname() + (msg.isBlank() ? "" : ": " + msg));
        }
    }

    private String v5Url(String action, Record r) {
        StringBuilder u = new StringBuilder("/admin/api.php?customdns&action=").append(action);
        if (r != null) u.append("&ip=").append(enc(r.value())).append("&domain=").append(enc(r.hostname()));
        if (!secret.isEmpty()) u.append("&auth=").append(enc(secret));
        return u.toString();
    }

    private HttpResponse<String> get(String pathAndQuery) {
        HttpResponse<String> res = send("GET", pathAndQuery, null, false);
        if (res.statusCode() != 200) throw new DnsProviderException("Pi-hole API returned HTTP " + res.statusCode());
        return res;
    }

    // ------------------------------------------------------------------ helpers

    /** 6 when /api/auth exists, else 5. */
    int version() {
        Integer v = version;
        if (v != null) return v;
        HttpResponse<String> res = send("GET", "/api/auth", null, false);
        v = res.statusCode() == 404 ? 5 : 6;
        version = v;
        log.info("[DNS] Pi-hole at {} speaks API v{}", baseUrl, v);
        return v;
    }

    private static JsonNode json(String body) {
        try {
            return body == null || body.isBlank() ? JSON.createObjectNode() : JSON.readTree(body);
        } catch (IOException e) {
            throw new DnsProviderException("Pi-hole returned an unexpected response");
        }
    }

    static String pathSegment(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
