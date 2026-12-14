package com.triprush.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.triprush.TripRushApplication;
import com.triprush.catalog.SaleState;
import com.triprush.catalog.StaySummary;
import com.triprush.support.MySqlContainerSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * PROJECT_PLAN 7, 11 Phase 3, 14.4: same-key successful loader runs, reload after a failure, independent loads of
 * different keys, and the cache-bypassing re-check, each checked against the SELECTs MySQL actually executed. The
 * cache is the production configuration (5m, 10,000, stats) on a controlled ticker; the reader is the real
 * transactional {@link StayReader} behind a 100ms load delay.
 */
@Tag("integration")
@Tag("cache")
@SpringBootTest(classes = TripRushApplication.class)
class StayCacheLoadingIntegrationTest {
    static final Duration TTL = Duration.ofMinutes(5);
    static final int CALLERS = 30;

    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
    }

    @Autowired
    JdbcClient jdbc;
    @Autowired
    StayReader realReader;
    @Autowired
    javax.sql.DataSource dataSource;

    ManualTicker ticker;
    ControlledReader reader;
    MeterRegistry registry;
    StayCatalogService service;
    StaySqlCounter sql;
    ConcurrentCalls calls;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.sql("delete from stay_review_summaries").update();
        jdbc.sql("delete from stays").update();
        ticker = new ManualTicker();
        reader = new ControlledReader(realReader, 100);
        registry = new SimpleMeterRegistry();
        service = new StayCatalogService(reader, registry, StayCatalogService.newCache(TTL, 10_000, ticker));
        sql = new StaySqlCounter(dataSource);
        calls = new ConcurrentCalls(CALLERS);
    }

    @AfterEach
    void tearDown() throws Exception {
        calls.close();
        sql.close();
    }

    long insertStay(String name, String status) {
        jdbc.sql("insert into stays (name, description, sale_status, time_zone, created_at, updated_at) "
                + "values (?, '도심 숙소', ?, 'Asia/Seoul', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))")
                .params(name, status).update();
        return jdbc.sql("select last_insert_id()").query(Long.class).single();
    }

    double loads(String result) {
        return registry.get(StayCatalogService.LOADS).tag("result", result).counter().count();
    }

    @Test
    void sameKeyMissesAfterExpiryRunOneLoaderAndOneSelect() throws Exception {
        long id = insertStay("Hot", "ACTIVE");
        StaySummary expected = service.findForDetail(id).orElseThrow();
        ticker.advance(TTL.plusMillis(1));
        service.resetMaxLoadsInFlight();
        long selectsBefore = sql.quietBaseline();
        double loadsBefore = loads("found");

        var outcomes = calls.run(i -> service.findForDetail(id));

        assertThat(outcomes).allSatisfy(o -> assertThat(o.value()).contains(expected));
        assertThat(loads("found") - loadsBefore).isEqualTo(1);
        assertThat(sql.selects() - selectsBefore).isEqualTo(1);
        assertThat(service.maxLoadsInFlight()).isEqualTo(1);
    }

    @Test
    void getIfPresentPutComparisonLoadsTheSameKeyManyTimes() throws Exception {
        long id = insertStay("Hot", "ACTIVE");
        GetIfPresentPutLoading racy = new GetIfPresentPutLoading(service);
        StaySummary expected = racy.findForDetail(id).orElseThrow();
        ticker.advance(TTL.plusMillis(1));
        service.resetMaxLoadsInFlight();
        long selectsBefore = sql.quietBaseline();

        var outcomes = calls.run(i -> racy.findForDetail(id));

        assertThat(outcomes).allSatisfy(o -> assertThat(o.value()).contains(expected));
        long selects = sql.selects() - selectsBefore;
        // Every caller passes getIfPresent inside the 100ms window: the duplicates are what atomic loading removes.
        assertThat(selects).isGreaterThan(1).isEqualTo((long) (loads("found") - 1));
        assertThat(service.maxLoadsInFlight()).isGreaterThan(1);
    }

    @Test
    void failedLoadStoresNothingAndTheNextRequestReloads() throws Exception {
        long id = insertStay("Flaky", "ACTIVE");
        reader.failing.set(true);
        long selectsBefore = sql.quietBaseline();

        var outcomes = calls.run(i -> service.findForDetail(id));

        assertThat(outcomes).allSatisfy(o -> assertThat(o.error()).isInstanceOf(IllegalStateException.class));
        assertThat(service.cache().getIfPresent(id)).isNull();
        // Waiters do not share a failure: each retries the load in turn (retrying loads, measured separately).
        assertThat(loads("failure")).isEqualTo(CALLERS);
        assertThat(sql.selects() - selectsBefore).isZero();

        reader.failing.set(false);
        assertThat(service.findForDetail(id)).isPresent();
        assertThat(service.findForDetail(id)).isPresent();
        assertThat(loads("found")).isEqualTo(1);
        assertThat(sql.selects() - selectsBefore).isEqualTo(1);
    }

    @Test
    void missingAndInactiveResultsAreReloadedEveryTime() throws Exception {
        long inactive = insertStay("Closed", "INACTIVE");
        long selectsBefore = sql.quietBaseline();
        for (int i = 0; i < 3; i++) {
            assertThat(service.findForDetail(inactive)).isEmpty();
            assertThat(service.findForDetail(inactive + 10_000)).isEmpty();
        }
        assertThat(loads("absent")).isEqualTo(6);
        assertThat(sql.selects() - selectsBefore).isEqualTo(6);
        assertThat(service.cache().estimatedSize()).isZero();
    }

    @Test
    void differentKeysLoadIndependentlyAndConcurrently() throws Exception {
        List<Long> ids = List.of(insertStay("A", "ACTIVE"), insertStay("B", "ACTIVE"), insertStay("C", "ACTIVE"),
                insertStay("D", "ACTIVE"));
        long selectsBefore = sql.quietBaseline();

        var outcomes = calls.run(i -> service.findForDetail(ids.get(i % ids.size())));

        for (int i = 0; i < CALLERS; i++) {
            assertThat(outcomes.get(i).value().orElseThrow().id()).isEqualTo(ids.get(i % ids.size()));
        }
        assertThat(loads("found")).isEqualTo(ids.size());
        assertThat(sql.selects() - selectsBefore).isEqualTo(ids.size());
        // One key's loader does not block another key's: their windows overlap.
        assertThat(service.maxLoadsInFlight()).isGreaterThan(1);
    }

    @Test
    void reCheckBypassesTheCacheAndReadsTheCurrentStateEveryTime() throws Exception {
        long id = insertStay("Stale", "ACTIVE");
        StaySummary cached = service.findForDetail(id).orElseThrow();
        jdbc.sql("update stays set sale_status = 'INACTIVE' where id = ?").param(id).update();
        Cache<Long, StaySummary> cache = service.cache();
        CacheStats statsBefore = cache.stats();
        long selectsBefore = sql.quietBaseline();

        for (int i = 0; i < 5; i++) {
            assertThat(service.currentSaleState(id)).contains(new SaleState(id, false, ZoneId.of("Asia/Seoul")));
        }

        assertThat(sql.selects() - selectsBefore).isEqualTo(5);
        assertThat(cache.stats()).isEqualTo(statsBefore);
        assertThat(cache.getIfPresent(id)).isEqualTo(cached);
        // The detail cache keeps serving the stale ACTIVE summary until expiry (read-only MVP, CACHE_POLICY).
        assertThat(service.findForDetail(id)).contains(cached);
        assertThat(sql.selects() - selectsBefore).isEqualTo(5);
        ticker.advance(TTL.plusMillis(1));
        assertThat(service.findForDetail(id)).isEqualTo(Optional.empty());
        assertThat(sql.selects() - selectsBefore).isEqualTo(6);
    }
}
