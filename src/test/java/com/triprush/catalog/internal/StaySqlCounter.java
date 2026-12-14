package com.triprush.catalog.internal;

import com.triprush.support.MySqlContainerSupport;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * Server-side count of SELECT statements MySQL actually executed ({@code Com_select}, summed over all sessions), so
 * cache tests observe real SQL and not only the application's loader counter. Callers measure windows in which the
 * only SELECTs are the stay reads under test. Reads as root on its own connection; SHOW STATUS is not a SELECT.
 *
 * <p>The performance_schema digest summary was rejected: with 30 concurrent identical statements it under-counted by
 * 1-3 in 7 of 15 probe rounds while {@code Com_select} matched the loader count every time (docs/CACHE_POLICY.md).
 */
final class StaySqlCounter implements AutoCloseable {
    private final Connection connection;

    /**
     * Opening a pool connection runs driver initialisation SELECTs, so measuring starts only once the application
     * pool holds its fixed number of connections (minimumIdle = maximumPoolSize).
     */
    StaySqlCounter(DataSource dataSource) throws Exception {
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (hikari.getHikariPoolMXBean().getTotalConnections() < hikari.getMaximumPoolSize()) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("application pool did not fill");
            }
            Thread.sleep(20);
        }
        this.connection = DriverManager.getConnection(MySqlContainerSupport.jdbcUrl(), "root",
                MySqlContainerSupport.MYSQL.getPassword());
    }

    /**
     * Start of a measuring window: waits until no other session is issuing SELECTs (two reads 100ms apart agree,
     * bounded to 3s), so background work such as another cached test context filling its pool stays outside.
     */
    long quietBaseline() throws SQLException, InterruptedException {
        long previous = selects();
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (System.nanoTime() < deadline) {
            Thread.sleep(100);
            long current = selects();
            if (current == previous) {
                return current;
            }
            previous = current;
        }
        throw new IllegalStateException("SELECT activity did not settle before measuring");
    }

    long selects() throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("show global status like 'Com_select'");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(2);
        }
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }
}
