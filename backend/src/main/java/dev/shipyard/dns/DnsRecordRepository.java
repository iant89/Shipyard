package dev.shipyard.dns;

import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class DnsRecordRepository {
    private static final RowMapper<DnsRecord> MAPPER = (rs, i) -> new DnsRecord(rs.getString("id"), rs.getString("hostname"),
            rs.getString("record_type"), rs.getString("value"), rs.getInt("ttl"), rs.getString("application_id"), rs.getString("server_id"),
            rs.getInt("managed_by_shipyard") == 1, rs.getString("provider"), rs.getString("status"), rs.getString("detail"),
            rs.getString("created_at"), rs.getString("updated_at"));

    private final JdbcTemplate jdbc;

    public DnsRecordRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<DnsRecord> findAll() {
        return jdbc.query("SELECT * FROM dns_records ORDER BY hostname", MAPPER);
    }

    public List<DnsRecord> findByApplication(String applicationId) {
        return jdbc.query("SELECT * FROM dns_records WHERE application_id = ? ORDER BY hostname", MAPPER, applicationId);
    }

    public Optional<DnsRecord> find(String hostname, String type) {
        return jdbc.query("SELECT * FROM dns_records WHERE hostname = ? AND record_type = ?", MAPPER, hostname, type).stream().findFirst();
    }

    public void insert(DnsRecord r) {
        jdbc.update("INSERT INTO dns_records(id, hostname, record_type, value, ttl, application_id, server_id, managed_by_shipyard, provider,"
                        + " status, detail, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                r.id(), r.hostname(), r.recordType(), r.value(), r.ttl(), r.applicationId(), r.serverId(), r.managedByShipyard() ? 1 : 0,
                r.provider(), r.status(), r.detail(), r.createdAt(), r.updatedAt());
    }

    public void update(DnsRecord r) {
        jdbc.update("UPDATE dns_records SET value = ?, ttl = ?, application_id = ?, managed_by_shipyard = ?, provider = ?, status = ?, detail = ?,"
                        + " updated_at = ? WHERE id = ?",
                r.value(), r.ttl(), r.applicationId(), r.managedByShipyard() ? 1 : 0, r.provider(), r.status(), r.detail(), r.updatedAt(), r.id());
    }

    public void delete(String id) {
        jdbc.update("DELETE FROM dns_records WHERE id = ?", id);
    }

    public long countManaged() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM dns_records WHERE managed_by_shipyard = 1", Long.class);
        return n == null ? 0 : n;
    }
}
