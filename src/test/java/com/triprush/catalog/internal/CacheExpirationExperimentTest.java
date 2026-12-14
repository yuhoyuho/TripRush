package com.triprush.catalog.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.triprush.TripRushApplication;
import com.triprush.catalog.StaySummary;
import com.triprush.support.MySqlContainerSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * PROJECT_PLAN 9.2 Cache Expiration Test and 9.3 "중복 로딩 ↔ 원자적 로딩": one popular stay, the cache filled, a
 * controlled expiry, then 30 requests released at once. Cache size, TTL (5m policy on a manual ticker), expiry
 * boundary, callers and the 100ms load delay are fixed; only the loading method changes. Modes alternate per round
 * (9.1 순서 교차). A failure series measures retrying loads separately from successful ones (7절).
 *
 * <p>Every run asserts the invariants. With {@code -PexperimentOut=<file>} the per-round record is also written; the
 * phase3-cache gate checks that record.
 */
@Tag("integration")
@Tag("cache")
@SpringBootTest(classes = TripRushApplication.class)
class CacheExpirationExperimentTest {
    static final Duration TTL = Duration.ofMinutes(5);
    static final int CALLERS = 30;
    static final int ROUNDS = 20;
    static final int FAILURE_ROUNDS = 3;
    static final long DELAY_MS = 100;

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

    record Setup(String mode, ManualTicker ticker, ControlledReader reader, MeterRegistry registry,
            StayCatalogService service, LongFunction<Optional<StaySummary>> lookup) {
        double loads(String result) {
            return registry.get(StayCatalogService.LOADS).tag("result", result).counter().count();
        }
    }

    Setup setup(String mode) {
        ManualTicker ticker = new ManualTicker();
        ControlledReader reader = new ControlledReader(realReader, DELAY_MS);
        MeterRegistry registry = new SimpleMeterRegistry();
        StayCatalogService service = new StayCatalogService(reader, registry,
                StayCatalogService.newCache(TTL, 10_000, ticker));
        LongFunction<Optional<StaySummary>> lookup = mode.equals("atomic") ? service::findForDetail
                : new GetIfPresentPutLoading(service)::findForDetail;
        return new Setup(mode, ticker, reader, registry, service, lookup);
    }

    static double percentile(List<Double> sorted, double p) {
        int rank = (int) Math.ceil(p / 100.0 * sorted.size());
        return sorted.get(Math.max(0, rank - 1));
    }

    static double ms(long nanos) {
        return Math.round(nanos / 10_000.0) / 100.0;
    }

    Map<String, Object> round(Setup s, int round, long id, StaySummary expected, StaySqlCounter sql,
            ConcurrentCalls calls, boolean failing) throws Exception {
        s.lookup().apply(id);
        s.ticker().advance(TTL.plusMillis(1));
        s.reader().failing.set(failing);
        s.service().resetMaxLoadsInFlight();
        CacheStats statsBefore = s.service().cache().stats();
        double foundBefore = s.loads("found");
        double failedBefore = s.loads("failure");
        long selectsBefore = sql.quietBaseline();

        var outcomes = calls.run(i -> s.lookup().apply(id));

        long selects = sql.selects() - selectsBefore;
        s.reader().failing.set(false);
        CacheStats stats = s.service().cache().stats().minus(statsBefore);
        List<Double> latencies = outcomes.stream().map(o -> ms(o.nanos())).sorted().toList();
        long correct = outcomes.stream().filter(o -> o.error() == null && o.value().equals(Optional.of(expected)))
                .count();
        long errors = outcomes.stream().filter(o -> o.error() != null).count();
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("mode", s.mode());
        record.put("round", round);
        record.put("failing_loader", failing);
        record.put("callers", CALLERS);
        record.put("correct_responses", correct);
        record.put("errors", errors);
        record.put("db_selects", selects);
        record.put("loader_runs_success", (long) (s.loads("found") - foundBefore));
        record.put("loader_runs_failure", (long) (s.loads("failure") - failedBefore));
        record.put("max_concurrent_loads", s.service().maxLoadsInFlight());
        record.put("cache_hits", stats.hitCount());
        record.put("cache_misses", stats.missCount());
        record.put("cache_evictions", stats.evictionCount());
        record.put("p50_ms", percentile(latencies, 50));
        record.put("p95_ms", percentile(latencies, 95));
        record.put("p99_ms", percentile(latencies, 99));
        record.put("max_ms", latencies.getLast());
        record.put("latencies_ms", latencies);
        return record;
    }

    @Test
    void atomicLoadingConvergesToOneReloadPerExpiry() throws Exception {
        jdbc.sql("delete from stay_review_summaries").update();
        jdbc.sql("delete from stays").update();
        jdbc.sql("insert into stays (name, description, sale_status, time_zone, created_at, updated_at) "
                + "values ('Popular', '인기 숙소', 'ACTIVE', 'Asia/Seoul', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))")
                .update();
        long id = jdbc.sql("select last_insert_id()").query(Long.class).single();
        StaySummary expected = realReader.activeSummary(id).orElseThrow();
        Setup atomic = setup("atomic");
        Setup racy = setup("get-if-present-put");
        List<Map<String, Object>> rounds = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();
        try (StaySqlCounter sql = new StaySqlCounter(dataSource); ConcurrentCalls calls = new ConcurrentCalls(CALLERS)) {
            for (int r = 1; r <= ROUNDS; r++) {
                List<Setup> order = r % 2 == 1 ? List.of(atomic, racy) : List.of(racy, atomic);
                for (Setup s : order) {
                    rounds.add(round(s, r, id, expected, sql, calls, false));
                }
            }
            Setup failing = setup("atomic");
            for (int r = 1; r <= FAILURE_ROUNDS; r++) {
                failures.add(round(failing, r, id, expected, sql, calls, true));
            }
            failures.add(round(failing, FAILURE_ROUNDS + 1, id, expected, sql, calls, false));
        }

        for (Map<String, Object> r : rounds) {
            assertThat(r.get("correct_responses")).as("contract %s", r).isEqualTo((long) CALLERS);
            if (r.get("mode").equals("atomic")) {
                assertThat(r.get("db_selects")).as("atomic %s", r).isEqualTo(1L);
                assertThat(r.get("loader_runs_success")).isEqualTo(1L);
                assertThat(r.get("max_concurrent_loads")).isEqualTo(1);
            } else {
                assertThat((long) r.get("db_selects")).as("racy %s", r).isEqualTo((long) r.get("loader_runs_success"));
            }
        }
        long racySelects = rounds.stream().filter(r -> !r.get("mode").equals("atomic"))
                .mapToLong(r -> (long) r.get("db_selects")).sum();
        assertThat(racySelects).isGreaterThan(ROUNDS);
        for (Map<String, Object> f : failures.subList(0, FAILURE_ROUNDS)) {
            assertThat(f.get("errors")).isEqualTo((long) CALLERS);
            assertThat(f.get("db_selects")).isEqualTo(0L);
        }
        assertThat(failures.getLast().get("db_selects")).isEqualTo(1L);
        assertThat(failures.getLast().get("correct_responses")).isEqualTo((long) CALLERS);

        String out = System.getProperty("triprush.experiment.out", "");
        if (!out.isBlank()) {
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("experiment", "phase3-cache-expiration");
            doc.put("recorded_at", Instant.now().toString());
            doc.put("plan", "PROJECT_PLAN 9.2 Cache Expiration Test, 9.3 중복 로딩 ↔ 원자적 로딩");
            doc.put("conditions", Map.of(
                    "cache", "StayCatalogService.newCache: expireAfterWrite 5m, maximumSize 10000, recordStats",
                    "clock", "ManualTicker advanced by TTL+1ms before each round (controlled expiry, not wall time)",
                    "callers", CALLERS, "rounds_per_mode", ROUNDS, "order", "odd rounds atomic first, even racy first",
                    "load_delay_ms", DELAY_MS,
                    "load_delay_placement", "before the read transaction; no pool connection is held while waiting",
                    "database", "MySQL " + System.getProperty("triprush.mysql.image", "mysql:8.4.13")
                            + " (Testcontainers), real StayReader read transaction",
                    "sql_count", "MySQL global Com_select delta; the window runs only the stay load SELECTs",
                    "latency", "per caller from the shared start gate to the lookup return (in-process)"));
            doc.put("rounds", rounds);
            doc.put("failure_series", failures);
            Path path = Path.of(out);
            Files.createDirectories(path.toAbsolutePath().getParent());
            Files.writeString(path, JsonMapper.builder().build().writerWithDefaultPrettyPrinter()
                    .writeValueAsString(doc) + "\n");
        }
    }
}
