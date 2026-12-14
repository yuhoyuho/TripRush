package com.triprush.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * phase3-cache gate evidence (PROJECT_PLAN 9.2 Hot Key / Cache Expiration, 9.3 Caffeine OFF ↔ ON and 중복 ↔ 원자적
 * 로딩, 11 Phase 3 완료 조건): checks the recorded runs against the raw k6 summaries and the expiration record. It
 * reads evidence only; producing it is perf/cache.py and CacheExpirationExperimentTest.
 */
@Tag("cache-evidence")
class Phase3CacheEvidenceTest {
    static final Path DIR = Path.of("docs/experiments/phase3");
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final int REPS = 3;

    static JsonNode read(Path path) throws IOException {
        return JSON.readTree(Files.readString(path));
    }

    static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    static List<JsonNode> runs() throws IOException {
        List<JsonNode> runs = new ArrayList<>();
        try (Stream<Path> files = Files.list(DIR.resolve("hotkey"))) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("hotkey-(on|off)-r[0-9]\\.json"))
                    .sorted().toList()) {
                runs.add(read(file));
            }
        }
        return runs;
    }

    static List<JsonNode> valid(String group) throws IOException {
        return runs().stream().filter(r -> r.get("group").asString().equals(group) && r.get("valid").asBoolean())
                .toList();
    }

    static double measure(JsonNode summary, String metric, String field) {
        JsonNode node = summary.get("metrics").get(metric + "{scenario:measure}");
        return node == null || node.get(field) == null ? 0 : node.get(field).asDouble();
    }

    @Test
    void bothGroupsHaveThreeValidRunsAtTheBaselineRate() throws IOException {
        assertThat(valid("off")).hasSizeGreaterThanOrEqualTo(REPS);
        assertThat(valid("on")).hasSizeGreaterThanOrEqualTo(REPS);
        for (JsonNode run : runs()) {
            if (!run.get("valid").asBoolean()) {
                assertThat(run.get("reasons")).as("%s invalid runs name a reason", run.get("run")).isNotEmpty();
                continue;
            }
            JsonNode k6 = run.get("k6");
            assertThat(run.get("rate").asInt()).isEqualTo(110);
            assertThat(run.get("warmup_seconds").asInt()).isEqualTo(60);
            assertThat(run.get("measure_seconds").asInt()).isEqualTo(180);
            assertThat(run.get("config").get("profile").asString()).isEqualTo("cg4");
            assertThat(k6.get("dropped").asDouble()).isZero();
            assertThat(k6.get("achieved_rate").asDouble()).isGreaterThanOrEqualTo(110 * 0.98);
            assertThat(k6.get("checks_rate").asDouble()).as("%s contract checks", run.get("run")).isEqualTo(1.0);
            assertThat(run.get("drain").get("idle").asBoolean()).isTrue();
            assertThat(run.get("host").get("before").get("power").asString()).isEqualTo("AC");
            // 95% of the measured iterations go to the popular stay.
            assertThat(k6.get("hot_requests").asDouble() / k6.get("iterations").asDouble()).isBetween(0.949, 0.951);
        }
    }

    @Test
    void recordsMatchTheRawK6Summaries() throws Exception {
        for (JsonNode run : runs()) {
            Path summaryPath = DIR.resolve(run.get("summary_file").asString());
            assertThat(sha256(summaryPath)).as("%s summary hash", run.get("run"))
                    .isEqualTo(run.get("summary_sha256").asString());
            JsonNode summary = read(summaryPath);
            JsonNode k6 = run.get("k6");
            assertThat(k6.get("requests").asDouble()).isEqualTo(measure(summary, "http_reqs", "count"));
            assertThat(k6.get("dropped").asDouble()).isEqualTo(measure(summary, "dropped_iterations", "count"));
            assertThat(k6.get("hot_requests").asDouble()).isEqualTo(measure(summary, "hot_requests", "count"));
            assertThat(k6.get("p95_ms").asDouble()).isEqualTo(measure(summary, "http_req_duration", "p(95)"));
            assertThat(k6.get("p99_ms").asDouble()).isEqualTo(measure(summary, "http_req_duration", "p(99)"));
        }
    }

    @Test
    void cacheOffLoadsTheStayOnEveryRequest() throws IOException {
        for (JsonNode run : valid("off")) {
            JsonNode cache = run.get("cache");
            assertThat(cache.get("hit_rate").isNull()).as("no cache metrics when OFF").isTrue();
            double requests = run.get("counters_delta").get("server_detail_requests").asDouble();
            // Loads are counted when a request starts and server requests when it completes, so the requests in
            // flight at the two snapshots differ by a handful (≤ 0.5%).
            assertThat(cache.get("db_loads_total").asDouble()).as(run.get("run").asString())
                    .isCloseTo(requests, org.assertj.core.data.Percentage.withPercentage(0.5));
        }
    }

    @Test
    void popularKeyCacheCutsStayLoadsAndServerSelects() throws IOException {
        double maxOnLoads = valid("on").stream().mapToDouble(r -> r.get("cache").get("db_loads_total").asDouble())
                .max().orElseThrow();
        double minOffLoads = valid("off").stream().mapToDouble(r -> r.get("cache").get("db_loads_total").asDouble())
                .min().orElseThrow();
        double maxOnSelects = valid("on").stream().mapToDouble(r -> r.get("cache").get("com_select").asDouble())
                .max().orElseThrow();
        double minOffSelects = valid("off").stream().mapToDouble(r -> r.get("cache").get("com_select").asDouble())
                .min().orElseThrow();
        assertThat(maxOnLoads).isLessThan(minOffLoads * 0.1);
        assertThat(maxOnSelects).isLessThan(minOffSelects);
        for (JsonNode run : valid("on")) {
            JsonNode cache = run.get("cache");
            // A load happens only on a miss; misses of missing/inactive stays also load (never stored).
            assertThat(cache.get("db_loads_total").asDouble()).isLessThanOrEqualTo(cache.get("misses").asDouble());
            assertThat(cache.get("hit_rate").asDouble()).as("%s hit rate (9.5 가설 ≥ 0.90)", run.get("run"))
                    .isGreaterThanOrEqualTo(0.90);
        }
    }

    @Test
    void controlledExpiryReloadsOnceWithAtomicLoadingAndManyTimesWithout() throws IOException {
        JsonNode doc = read(DIR.resolve("expiration.json"));
        List<JsonNode> atomic = new ArrayList<>();
        List<JsonNode> racy = new ArrayList<>();
        doc.get("rounds").forEach(r -> (r.get("mode").asString().equals("atomic") ? atomic : racy).add(r));
        assertThat(atomic).hasSizeGreaterThanOrEqualTo(20);
        assertThat(racy).hasSameSizeAs(atomic);
        for (JsonNode r : atomic) {
            assertThat(r.get("db_selects").asLong()).isEqualTo(1);
            assertThat(r.get("loader_runs_success").asLong()).isEqualTo(1);
            assertThat(r.get("max_concurrent_loads").asInt()).isEqualTo(1);
            assertThat(r.get("correct_responses").asInt()).isEqualTo(r.get("callers").asInt());
        }
        for (JsonNode r : racy) {
            assertThat(r.get("db_selects").asLong()).isEqualTo(r.get("loader_runs_success").asLong());
            assertThat(r.get("correct_responses").asInt()).isEqualTo(r.get("callers").asInt());
        }
        assertThat(racy.stream().mapToLong(r -> r.get("db_selects").asLong()).sum()).isGreaterThan(racy.size());
        List<JsonNode> failures = new ArrayList<>();
        doc.get("failure_series").forEach(failures::add);
        assertThat(failures.getLast().get("failing_loader").asBoolean()).isFalse();
        assertThat(failures.getLast().get("db_selects").asLong()).isEqualTo(1);
        for (JsonNode f : failures.subList(0, failures.size() - 1)) {
            assertThat(f.get("errors").asInt()).isEqualTo(f.get("callers").asInt());
            assertThat(f.get("loader_runs_failure").asLong()).isPositive();
        }
    }
}
