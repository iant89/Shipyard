package dev.shipyard.proxy;

import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class ProxyRouteRepository {
    private static final RowMapper<ProxyRoute> MAPPER = (rs, i) -> new ProxyRoute(rs.getString("id"), rs.getString("hostname"),
            rs.getString("upstream_host"), (Integer) rs.getObject("upstream_port"), rs.getString("protocol"), rs.getString("application_id"),
            rs.getString("server_id"), rs.getInt("enabled") == 1, rs.getInt("tls_enabled") == 1, rs.getString("status"), rs.getString("detail"),
            rs.getString("created_at"), rs.getString("updated_at"));

    private final JdbcTemplate jdbc;

    public ProxyRouteRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ProxyRoute> findAll() {
        return jdbc.query("SELECT * FROM proxy_routes ORDER BY hostname", MAPPER);
    }

    public List<ProxyRoute> findByApplication(String applicationId) {
        return jdbc.query("SELECT * FROM proxy_routes WHERE application_id = ? ORDER BY hostname", MAPPER, applicationId);
    }

    public Optional<ProxyRoute> findById(String id) {
        return jdbc.query("SELECT * FROM proxy_routes WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    public Optional<ProxyRoute> findByHostname(String hostname) {
        return jdbc.query("SELECT * FROM proxy_routes WHERE hostname = ?", MAPPER, hostname).stream().findFirst();
    }

    public void insert(ProxyRoute r) {
        jdbc.update("INSERT INTO proxy_routes(id, hostname, upstream_host, upstream_port, protocol, application_id, server_id, enabled, tls_enabled,"
                        + " status, detail, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                r.id(), r.hostname(), r.upstreamHost(), r.upstreamPort(), r.protocol(), r.applicationId(), r.serverId(), r.enabled() ? 1 : 0,
                r.tlsEnabled() ? 1 : 0, r.status(), r.detail(), r.createdAt(), r.updatedAt());
    }

    public void update(ProxyRoute r) {
        jdbc.update("UPDATE proxy_routes SET hostname = ?, upstream_host = ?, upstream_port = ?, protocol = ?, enabled = ?, tls_enabled = ?, status = ?,"
                        + " detail = ?, updated_at = ? WHERE id = ?",
                r.hostname(), r.upstreamHost(), r.upstreamPort(), r.protocol(), r.enabled() ? 1 : 0, r.tlsEnabled() ? 1 : 0, r.status(), r.detail(),
                r.updatedAt(), r.id());
    }

    public void delete(String id) {
        jdbc.update("DELETE FROM proxy_routes WHERE id = ?", id);
    }
}
