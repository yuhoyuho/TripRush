package com.triprush.spike.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.triprush.spike.catalog.StayCatalog;
import com.triprush.spike.support.MySqlContainerSupport;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.util.TimeZone;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** §14.2 mysql-jpa-flyway: PROJECT_PLAN 4.1 constraints, UTC round trip, read transaction end and DB limits. */
@SpringBootTest
class MysqlJpaFlywayTest {
    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    StayRepository stays;
    @Autowired
    StayCatalog catalog;
    @Autowired
    DataSource dataSource;

    @BeforeEach
    void clean() {
        jdbc.sql("delete from stay_review_summaries").update();
        jdbc.sql("delete from stays").update();
    }

    private long insertStay(String status) {
        jdbc.sql("insert into stays (name, description, sale_status, time_zone, created_at, updated_at) "
                + "values ('n', 'd', ?, 'Asia/Seoul', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))").param(status).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    private void insertSummary(long stayId, long count, String rating) {
        jdbc.sql("insert into stay_review_summaries values (?, ?, ?, UTC_TIMESTAMP(6))")
                .params(stayId, count, rating == null ? null : new java.math.BigDecimal(rating)).update();
    }

    /**
     * MySQL reports CHECK violations as error 3819 with SQLState HY000. Spring 7 leaves them uncategorized,
     * so the application must map vendor code 3819 itself (Phase 0 finding).
     */
    private static void assertCheckViolation(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String label) {
        assertThatThrownBy(call).as(label)
                .isInstanceOf(org.springframework.jdbc.UncategorizedSQLException.class)
                .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode()).isEqualTo(3819));
    }

    @Test
    void generatedIdsArePositiveAndSaleStatusIsExact() {
        assertThat(insertStay("ACTIVE")).isPositive();
        assertThat(insertStay("INACTIVE")).isPositive();
        for (String bad : new String[] {"active", "ACTIVE ", "Inactive", "UNKNOWN", ""}) {
            assertCheckViolation(() -> insertStay(bad), bad);
        }
        assertThatThrownBy(() -> insertStay(null)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void reviewSummaryConstraints() {
        long stay = insertStay("ACTIVE");
        insertSummary(stay, 0, null);
        jdbc.sql("delete from stay_review_summaries").update();
        insertSummary(stay, 3, "1.00");
        jdbc.sql("update stay_review_summaries set average_rating = 5.00").update();
        jdbc.sql("delete from stay_review_summaries").update();
        long other = insertStay("ACTIVE");
        Object[][] invalid = {{0L, "4.50"}, {3L, null}, {3L, "0.99"}, {3L, "5.01"}, {-1L, null}};
        for (Object[] row : invalid) {
            assertCheckViolation(() -> insertSummary(other, (Long) row[0], (String) row[1]), row[0] + "/" + row[1]);
        }
        assertThatThrownBy(() -> insertSummary(999_999L, 0, null)).isInstanceOf(DataIntegrityViolationException.class);
        insertSummary(other, 2, "4.50");
        assertThatThrownBy(() -> insertSummary(other, 1, "4.00")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("delete from stays where id = ?").param(other).update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void instantRoundTripIsUtcWhateverTheJvmZone() {
        assertThat(TimeZone.getDefault().getID()).isEqualTo("Asia/Seoul");
        Instant at = Instant.parse("2026-12-20T00:00:00.123456Z");
        StayEntity saved = stays.saveAndFlush(new StayEntity("n", "d", "ACTIVE", "Asia/Seoul", at));
        String stored = jdbc.sql("select date_format(created_at, '%Y-%m-%d %H:%i:%s.%f') from stays where id = ?")
                .param(saved.id).query(String.class).single();
        assertThat(stored).isEqualTo("2026-12-20 00:00:00.123456");
        assertThat(stays.findById(saved.id).orElseThrow().createdAt).isEqualTo(at);
    }

    @Test
    void saleStateProjectionReadsDbAndEndsTransaction() {
        long id = insertStay("ACTIVE");
        HikariPoolMXBean pool = ((HikariDataSource) dataSource).getHikariPoolMXBean();
        assertThat(catalog.currentSaleState(id)).contains(new StayCatalog.SaleState(id, true, ZoneId.of("Asia/Seoul")));
        jdbc.sql("update stays set sale_status = 'INACTIVE' where id = ?").param(id).update();
        assertThat(catalog.currentSaleState(id).orElseThrow().active()).isFalse();
        assertThat(catalog.findForDetail(id)).isEmpty();
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(pool.getActiveConnections()).isZero();
    }

    private HikariDataSource pool(int size, String extra) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(MySqlContainerSupport.jdbcUrl() + extra);
        config.setUsername(MySqlContainerSupport.MYSQL.getUsername());
        config.setPassword(MySqlContainerSupport.MYSQL.getPassword());
        config.setMaximumPoolSize(size);
        config.setConnectionTimeout(250);
        return new HikariDataSource(config);
    }

    @Test
    void poolSaturationFailsAtAcquisitionTimeout() throws Exception {
        try (HikariDataSource ds = pool(1, ""); Connection held = ds.getConnection()) {
            long start = System.nanoTime();
            assertThatThrownBy(ds::getConnection).isInstanceOf(SQLTransientConnectionException.class);
            long ms = (System.nanoTime() - start) / 1_000_000;
            System.out.println("hikari_acquire_timeout_ms=" + ms);
            assertThat(ms).isBetween(240L, 1_000L);
        }
    }

    @Test
    void queryTimeoutCancelsServerQueryAndKeepsConnection() throws Exception {
        try (HikariDataSource ds = pool(1, "")) {
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.setQueryTimeout(1);
                long start = System.nanoTime();
                assertThatThrownBy(() -> s.executeQuery("select sleep(5)")).isInstanceOf(SQLTimeoutException.class);
                long ms = (System.nanoTime() - start) / 1_000_000;
                System.out.println("query_timeout_elapsed_ms=" + ms);
                assertThat(ms).isBetween(900L, 2_500L);
                assertThat(c.isValid(1)).isTrue();
            }
            assertThat(runningSleeps()).isZero();
            assertThat(ds.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    @Test
    void socketTimeoutBoundsClientButNotServer() throws Exception {
        try (HikariDataSource ds = pool(1, "&socketTimeout=500")) {
            long start = System.nanoTime();
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                assertThatThrownBy(() -> s.executeQuery("select sleep(3)")).isInstanceOf(SQLException.class);
                long ms = (System.nanoTime() - start) / 1_000_000;
                System.out.println("socket_timeout_elapsed_ms=" + ms);
                assertThat(ms).isLessThan(1_500L);
                assertThat(c.isValid(1)).isFalse();
            }
            long serverSide = runningSleeps();
            System.out.println("server_sleep_queries_after_socket_timeout=" + serverSide);
            // Documented limit: a client socket timeout does not stop the server statement.
            assertThat(serverSide).isEqualTo(1);
            assertThat(ds.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    private long runningSleeps() {
        return jdbc.sql("select count(*) from information_schema.processlist where info like 'select sleep(%'")
                .query(Long.class).single();
    }
}
