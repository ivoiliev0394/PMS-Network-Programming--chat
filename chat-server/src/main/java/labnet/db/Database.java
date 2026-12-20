package labnet.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Connection pool (HikariCP), schema migrations (Flyway, {@code db/migration}) and transactions.
 * Limits: 8 connections, 3 s to get one, 5 s per SQL statement, so a stuck database fails a request
 * instead of holding a store thread forever.
 */
public final class Database implements AutoCloseable {
    public static final int POOL_SIZE = 8;
    public static final long CONNECTION_TIMEOUT_MS = 3_000, STATEMENT_TIMEOUT_MS = 5_000;

    @FunctionalInterface
    public interface Work<T> {
        /** Runs one database operation on the supplied connection. */
        T run(Connection connection) throws SQLException;
    }

    private final HikariDataSource pool;

    /** Configures the connection pool from the supplied database settings. */
    public Database(DbConfig config) {
        var settings = new HikariConfig();
        settings.setPoolName("pms-chat-db");
        settings.setJdbcUrl(config.url());
        settings.setUsername(config.user());
        settings.setPassword(config.password());
        settings.setMaximumPoolSize(POOL_SIZE);
        settings.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        settings.setInitializationFailTimeout(CONNECTION_TIMEOUT_MS);
        settings.addDataSourceProperty("options", "-c statement_timeout=" + STATEMENT_TIMEOUT_MS);
        settings.addDataSourceProperty("ApplicationName", "pms-chat");
        settings.addDataSourceProperty("connectTimeout", "3");
        settings.addDataSourceProperty("socketTimeout", "8");
        pool = new HikariDataSource(settings);
    }

    /** Returns the pooled data source for database operations. */
    public DataSource dataSource() { return pool; }

    /** Brings the schema to the newest version; returns the number of migrations applied now. */
    public int migrate() {
        return flyway(false).migrate().migrationsExecuted;
    }

    /** Checks only: erases the whole schema, then migrates it again. */
    public void recreate() {
        Flyway flyway = flyway(true);
        flyway.clean();
        flyway.migrate();
    }

    /** Builds the migration runner and controls schema cleanup through allowClean. */
    private Flyway flyway(boolean allowClean) {
        return Flyway.configure()
                .dataSource(pool)
                .locations("classpath:db/migration")
                .cleanDisabled(!allowClean)
                .load();
    }

    /** Runs {@code work} in one transaction: commit on success, rollback on any failure. */
    public <T> T inTransaction(Work<T> work) throws SQLException {
        try (Connection connection = pool.getConnection()) {
            connection.setAutoCommit(false);
            try {
                T result = work.run(connection);
                connection.commit();
                return result;
            } catch (Throwable failure) {
                try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                if (lostConnection(failure)) pool.getHikariPoolMXBean().softEvictConnections();
                throw failure;
            }
        }
    }

    /** Detects connection failures in SQLSTATE classes 08 and 57P so stale pooled connections can be evicted
     * before Hikari's next idle check. */
    private static boolean lostConnection(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && (sql.getSQLState().startsWith("08") || sql.getSQLState().startsWith("57P"))) return true;
        }
        return false;
    }

    /** Closes the pool and releases database connections. */
    @Override
    public void close() {
        pool.close();
    }
}
