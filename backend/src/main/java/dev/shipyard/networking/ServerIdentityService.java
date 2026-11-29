package dev.shipyard.networking;

import dev.shipyard.audit.AuditActions;
import dev.shipyard.audit.AuditService;
import dev.shipyard.common.Ids;
import dev.shipyard.common.Time;
import dev.shipyard.events.EventBus;
import dev.shipyard.events.EventTypes;
import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The persistent server identity: a UUID created once and kept in the database,
 * plus the hostname (configured in Shipyard, else the operating system's) and the
 * names derived from it: {@code saturn.local} (mDNS) and {@code saturn.home.arpa} (DNS).
 */
@Service
public class ServerIdentityService {
    /** A lock rather than synchronized: on JDK 21 a virtual thread blocking inside a monitor pins its carrier thread. */
    private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
    private static final Logger log = LoggerFactory.getLogger(ServerIdentityService.class);

    private record Row(String id, String hostname, String createdAt, String updatedAt) {}

    private final JdbcTemplate jdbc;
    private final NetworkSettingsService settings;
    private final NetworkInterfaceService interfaces;
    private final MdnsProvider mdns;
    private final NetworkProperties props;
    private final EventBus events;
    private final AuditService audit;
    private volatile Row row;

    public ServerIdentityService(JdbcTemplate jdbc, NetworkSettingsService settings, NetworkInterfaceService interfaces, MdnsProvider mdns,
                                 NetworkProperties props, EventBus events, AuditService audit) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.interfaces = interfaces;
        this.mdns = mdns;
        this.props = props;
        this.events = events;
        this.audit = audit;
    }

    /** The persistent server id, created on first use. */
    public String serverId() {
        lock.lock();
        try {
            return row().id();
        } finally {
            lock.unlock();
        }
    }

    public ServerIdentity identity() {
        Row r = row();
        NetworkSettings s = settings.get();
        String os = osHostname();
        String configured = r.hostname() != null ? r.hostname() : sanitizedOrNull(props.hostname());
        String hostname = configured != null ? configured : (Hostnames.sanitize(os) != null ? Hostnames.sanitize(os) : "shipyard-server");
        NetworkInterfaceService.Snapshot snap = interfaces.current();
        List<String> detected = snap.source().equals("container") ? List.of()
                : snap.interfaces().stream().filter(i -> i.up() && !i.loopback() && !i.kind().equals("DOCKER"))
                .flatMap(i -> i.ipv4Addresses().stream()).distinct().toList();
        return new ServerIdentity(r.id(), hostname, configured != null, os, hostname + ".local", s.dnsDomain(), hostname + "." + s.dnsDomain(),
                snap.primaryAddress(), snap.preferred() == null ? null : snap.preferred().name(), detected, r.createdAt(), r.updatedAt());
    }

    /** Sets the hostname (validated: lowercase, DNS-safe, one label). Null or blank returns to the operating system's hostname. */
    public ServerIdentity setHostname(String hostname) {
        lock.lock();
        try {
            String h = hostname == null || hostname.isBlank() ? null : Hostnames.serverHostname(hostname);
            ServerIdentity before = identity();
            jdbc.update("UPDATE server_identity SET hostname = ?, updated_at = ? WHERE id = ?", h, Time.now(), row().id());
            row = null;
            ServerIdentity after = identity();
            if (!before.hostname().equals(after.hostname())) {
                log.info("[NETWORK] Server hostname changed: old={} new={}", before.hostname(), after.hostname());
                audit.record(AuditActions.SERVER_IDENTITY_CHANGED, "SERVER", after.id(), Map.of("oldHostname", before.hostname(), "hostname", after.hostname()));
            }
            publishChanged(after);
            return after;
        } finally {
            lock.unlock();
        }
    }

    public void publishChanged(ServerIdentity id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("serverId", id.id());
        m.put("hostname", id.hostname());
        m.put("fqdn", id.fqdn());
        m.put("primaryAddress", id.primaryAddress());
        events.publish(EventTypes.SERVER_IDENTITY_CHANGED, null, null, m);
    }

    /** The operating system's hostname: the agent's (the host's) when it runs, else this process's. */
    public String osHostname() {
        try {
            MdnsProvider.Status st = mdns.status();
            if (st.osHostname() != null) return st.osHostname();
        } catch (RuntimeException ignored) {
            // fall back below
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return null;
        }
    }

    private Row row() {
        Row r = row;
        if (r != null) return r;
        {
            lock.lock();
            try {
                List<Row> rows = jdbc.query("SELECT * FROM server_identity LIMIT 1",
                        (rs, i) -> new Row(rs.getString("id"), rs.getString("hostname"), rs.getString("created_at"), rs.getString("updated_at")));
                if (rows.isEmpty()) {
                    String now = Time.now();
                    Row created = new Row(Ids.uuid(), null, now, now);
                    jdbc.update("INSERT INTO server_identity(id, hostname, created_at, updated_at) VALUES (?,?,?,?)", created.id(), null, now, now);
                    log.info("[NETWORK] Server identity created: serverId={}", created.id());
                    r = created;
                } else {
                    r = rows.get(0);
                }
                row = r;
                return r;
            } finally {
                lock.unlock();
            }
        }
    }

    private static String sanitizedOrNull(String s) {
        return s == null || s.isBlank() ? null : Hostnames.sanitize(s);
    }
}
