package dev.shipyard.testing;

import dev.shipyard.storage.DatabaseMigrator;
import java.nio.file.Path;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** A migrated SQLite database in a temporary directory, for tests without a Spring context. */
public final class TestDb {
    private TestDb() {}

    public static JdbcTemplate create(Path dir) {
        try {
            SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("test.db") + "?foreign_keys=on", true);
            ds.setAutoCommit(true);
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            jdbc.execute("PRAGMA foreign_keys = ON");
            new DatabaseMigrator(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds))).afterPropertiesSet();
            return jdbc;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
