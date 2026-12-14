package com.triprush.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.triprush.TripRushApplication;
import com.triprush.catalog.SaleState;
import com.triprush.catalog.StayCatalog;
import com.triprush.catalog.StaySummary;
import com.triprush.support.MySqlContainerSupport;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.ZoneId;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** CACHE_POLICY: 상세용 조회는 캐시, 재확인용 판매 상태는 캐시 우회 DB 프로젝션. 미존재·비활성은 저장하지 않는다. */
@Tag("integration")
@Tag("critical")
@SpringBootTest(classes = TripRushApplication.class)
class StayCatalogIntegrationTest {

    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    StayCatalog catalog;
    @Autowired
    StayCatalogService service;
    @Autowired
    DataSource dataSource;
    @Autowired
    MeterRegistry registry;

    @BeforeEach
    void clean() {
        jdbc.sql("delete from stay_review_summaries").update();
        jdbc.sql("delete from stays").update();
        service.invalidateAll();
    }

    long insertStay(String status) {
        jdbc.sql("insert into stays (name, description, sale_status, time_zone, created_at, updated_at) "
                + "values ('TripRush Hotel', '도심 숙소', ?, 'Asia/Seoul', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))")
                .param(status).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    void setStatus(long id, String status) {
        jdbc.sql("update stays set sale_status = ? where id = ?").params(status, id).update();
    }

    double loads() {
        return registry.get(StayCatalogService.LOADS).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    @Test
    void detailLookupIsCachedButSaleStateReadsTheDatabase() {
        long id = insertStay("ACTIVE");
        double before = loads();
        StaySummary summary = catalog.findForDetail(id).orElseThrow();
        assertThat(summary).isEqualTo(new StaySummary(id, "TripRush Hotel", "도심 숙소", ZoneId.of("Asia/Seoul")));

        setStatus(id, "INACTIVE");
        // Cache still holds ACTIVE (no invalidation in the read-only MVP) ...
        assertThat(catalog.findForDetail(id)).contains(summary);
        assertThat(loads() - before).isEqualTo(1);
        // ... while the re-check projection bypasses it.
        assertThat(catalog.currentSaleState(id)).contains(new SaleState(id, false, ZoneId.of("Asia/Seoul")));
        assertThat(loads() - before).isEqualTo(1);
    }

    @Test
    void missingAndInactiveStaysAreNotCached() {
        long id = insertStay("INACTIVE");
        assertThat(catalog.findForDetail(id)).isEmpty();
        assertThat(catalog.findForDetail(id + 1000)).isEmpty();
        setStatus(id, "ACTIVE");
        assertThat(catalog.findForDetail(id)).isPresent();
    }

    @Test
    void saleStateReadEndsItsTransactionAndReturnsTheConnection() throws Exception {
        long id = insertStay("ACTIVE");
        Optional<SaleState> state = catalog.currentSaleState(id);
        assertThat(state).contains(new SaleState(id, true, ZoneId.of("Asia/Seoul")));
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThat(catalog.currentSaleState(id + 1000)).isEmpty();
    }

    @Test
    void cacheStatisticsAreBound() {
        assertThat(registry.find("cache.gets").tag("cache", "stayDetail").functionCounters()).isNotEmpty();
    }
}
