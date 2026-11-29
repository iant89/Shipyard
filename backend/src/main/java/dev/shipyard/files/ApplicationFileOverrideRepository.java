package dev.shipyard.files;

import dev.shipyard.common.Time;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class ApplicationFileOverrideRepository {
    private static final RowMapper<ApplicationFileOverride> MAPPER = (rs, i) -> new ApplicationFileOverride(
            rs.getString("application_id"), rs.getString("path"), rs.getString("content"), rs.getString("updated_at"));

    private final JdbcTemplate jdbc;

    public ApplicationFileOverrideRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ApplicationFileOverride> findAll(String applicationId) {
        return jdbc.query("SELECT * FROM application_file_overrides WHERE application_id = ? ORDER BY path", MAPPER, applicationId);
    }

    public Optional<ApplicationFileOverride> find(String applicationId, String path) {
        return jdbc.query("SELECT * FROM application_file_overrides WHERE application_id = ? AND path = ?", MAPPER,
                applicationId, path).stream().findFirst();
    }

    public int count(String applicationId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM application_file_overrides WHERE application_id = ?", Integer.class,
                applicationId);
        return count == null ? 0 : count;
    }

    public ApplicationFileOverride save(String applicationId, String path, String content) {
        String now = Time.now();
        jdbc.update("""
                INSERT INTO application_file_overrides(application_id, path, content, updated_at) VALUES (?,?,?,?)
                ON CONFLICT(application_id, path) DO UPDATE SET content = excluded.content, updated_at = excluded.updated_at
                """, applicationId, path, content, now);
        return new ApplicationFileOverride(applicationId, path, content, now);
    }

    public boolean delete(String applicationId, String path) {
        return jdbc.update("DELETE FROM application_file_overrides WHERE application_id = ? AND path = ?", applicationId, path) > 0;
    }
}
