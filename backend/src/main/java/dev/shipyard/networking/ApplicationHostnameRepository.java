package dev.shipyard.networking;

import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class ApplicationHostnameRepository {
    private static final RowMapper<ApplicationHostname> MAPPER = (rs, i) -> new ApplicationHostname(rs.getString("application_id"),
            rs.getString("hostname"), rs.getInt("custom") == 1, rs.getInt("enabled") == 1, rs.getString("state"), rs.getString("detail"),
            rs.getString("created_at"), rs.getString("updated_at"));

    private final JdbcTemplate jdbc;

    public ApplicationHostnameRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ApplicationHostname> findAll() {
        return jdbc.query("SELECT * FROM application_hostnames ORDER BY hostname", MAPPER);
    }

    public Optional<ApplicationHostname> find(String applicationId) {
        return jdbc.query("SELECT * FROM application_hostnames WHERE application_id = ?", MAPPER, applicationId).stream().findFirst();
    }

    public Optional<ApplicationHostname> findByHostname(String hostname) {
        return jdbc.query("SELECT * FROM application_hostnames WHERE hostname = ?", MAPPER, hostname).stream().findFirst();
    }

    public void upsert(ApplicationHostname h) {
        jdbc.update("INSERT INTO application_hostnames(application_id, hostname, custom, enabled, state, detail, created_at, updated_at)"
                        + " VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(application_id) DO UPDATE SET hostname = excluded.hostname, custom = excluded.custom,"
                        + " enabled = excluded.enabled, state = excluded.state, detail = excluded.detail, updated_at = excluded.updated_at",
                h.applicationId(), h.hostname(), h.custom() ? 1 : 0, h.enabled() ? 1 : 0, h.state(), h.detail(), h.createdAt(), h.updatedAt());
    }

    public void setState(String applicationId, String state, String detail, String now) {
        jdbc.update("UPDATE application_hostnames SET state = ?, detail = ?, updated_at = ? WHERE application_id = ?", state, detail, now, applicationId);
    }

    public void delete(String applicationId) {
        jdbc.update("DELETE FROM application_hostnames WHERE application_id = ?", applicationId);
    }
}
