package dev.shipyard.mdns;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.shipyard.networking.MdnsProvider;
import dev.shipyard.networking.NetworkInterfaceInfo;
import dev.shipyard.storage.StorageLayout;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@link MdnsProvider} backed by the network agent ({@link MdnsResponder}, the {@code mdns}
 * compose service on the host network). They talk through files in {@code <data>/mdns}:
 * Shipyard writes {@code config.json}; the agent writes {@code status} (heartbeat and the
 * host's interfaces) and {@code discovered.json} (browse results).
 */
@Component
public class AgentMdnsProvider implements MdnsProvider {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(AgentMdnsProvider.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final long FRESH_SECONDS = 30;

    private final StorageLayout layout;

    public AgentMdnsProvider(StorageLayout layout) {
        this.layout = layout;
    }

    Path dir() {
        return layout.root().resolve("mdns");
    }

    @Override
    public String name() {
        return "Shipyard mDNS agent";
    }

    @Override
    public Status status() {
        Path f = dir().resolve("status");
        if (!Files.isRegularFile(f)) {
            return new Status(false, "The mDNS agent has not reported yet (docker compose service \"mdns\")", null, null, "DISABLED", 0,
                    List.of(), List.of(), null, List.of());
        }
        try {
            JsonNode n = JSON.readTree(f.toFile());
            long at = n.path("at").asLong();
            boolean fresh = Instant.ofEpochSecond(at).isAfter(Instant.now().minusSeconds(FRESH_SECONDS));
            List<NetworkInterfaceInfo> ifaces = new ArrayList<>();
            for (JsonNode i : n.path("interfaces")) {
                String name = i.path("name").asText();
                boolean loopback = i.path("loopback").asBoolean();
                List<String> v4 = strings(i.path("ipv4"));
                List<String> v6 = strings(i.path("ipv6"));
                String kind = NetworkInterfaceInfo.kindOf(name, loopback);
                boolean up = i.path("up").asBoolean();
                boolean candidate = up && !loopback && (kind.equals("ETHERNET") || kind.equals("WIFI") || kind.equals("OTHER"))
                        && v4.stream().anyMatch(a -> !a.startsWith("169.254."));
                ifaces.add(new NetworkInterfaceInfo(name, i.path("index").asInt(), up, loopback, i.path("multicast").asBoolean(),
                        i.path("mac").isNull() ? null : i.path("mac").asText(null), v4, v6, i.path("defaultRoute").asBoolean(), kind, candidate));
            }
            return new Status(fresh, fresh ? "Running" : "No heartbeat for " + (Instant.now().getEpochSecond() - at) + " seconds",
                    text(n, "osHostname"), text(n, "hostname"), n.path("hostnameState").asText("DISABLED"), n.path("otherResponders").asInt(),
                    strings(n.path("services")), fresh ? ifaces : List.of(), text(n, "defaultRoute"), strings(n.path("addresses")));
        } catch (IOException e) {
            return new Status(false, "Unreadable agent status: " + e.getMessage(), null, null, "DISABLED", 0, List.of(), List.of(), null, List.of());
        }
    }

    @Override
    public void apply(Advertisement ad) {
        lock.lock();
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("enabled", ad.enabled());
            m.put("hostname", ad.hostname());
            m.put("interfaces", ad.interfaces());
            List<Map<String, Object>> services = new ArrayList<>();
            for (ServiceAdvertisement s : ad.services()) {
                List<String> txt = new ArrayList<>();
                s.txt().forEach((k, v) -> txt.add(k + "=" + v));
                services.add(Map.of("instance", s.instance(), "type", s.type(), "port", s.port(), "txt", txt));
            }
            m.put("services", services);
            m.put("browse", ad.browseTypes());
            m.put("serverId", ad.serverId());
            try {
                String content = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(m) + "\n";
                Path file = dir().resolve("config.json");
                if (Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).equals(content)) return;
                StorageLayout.mkdirs(dir());
                Path tmp = dir().resolve(".config.json.tmp");
                Files.writeString(tmp, content, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                log.info("[MDNS] Advertisement updated: hostname={}.local enabled={} services={} interfaces={}", ad.hostname(), ad.enabled(),
                        ad.services().size(), ad.interfaces().isEmpty() ? "auto" : ad.interfaces());
            } catch (IOException e) {
                log.warn("[MDNS] Could not write the agent configuration: {}", e.getMessage());
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<ServiceInstance> browseResults() {
        Path f = dir().resolve("discovered.json");
        if (!Files.isRegularFile(f)) return List.of();
        try {
            List<ServiceInstance> out = new ArrayList<>();
            for (JsonNode s : JSON.readTree(f.toFile()).path("services")) {
                Map<String, String> txt = new LinkedHashMap<>();
                for (String kv : strings(s.path("txt"))) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) txt.put(kv.substring(0, eq), kv.substring(eq + 1));
                    else txt.put(kv, "");
                }
                out.add(new ServiceInstance(s.path("name").asText(), s.path("instance").asText(), s.path("type").asText(),
                        text(s, "host"), s.path("port").asInt(), txt, strings(s.path("addresses")), s.path("lastSeen").asLong(),
                        s.path("goodbye").asBoolean()));
            }
            return out;
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public void requestBrowse() {
        touch("browse");
    }

    @Override
    public void reannounce() {
        touch("announce");
    }

    /** The agent checks for these files every two seconds, acts, and deletes them. */
    private void touch(String name) {
        try {
            StorageLayout.mkdirs(dir());
            Files.writeString(dir().resolve(name), Instant.now().toString());
        } catch (IOException e) {
            log.warn("[MDNS] Could not signal the agent: {}", e.getMessage());
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        return v.isMissingNode() || v.isNull() || v.asText().isBlank() ? null : v.asText();
    }

    private static List<String> strings(JsonNode n) {
        List<String> out = new ArrayList<>();
        n.forEach(x -> out.add(x.asText()));
        return out;
    }
}
