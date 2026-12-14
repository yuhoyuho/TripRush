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
 * phase4-concurrency gate evidence (PROJECT_PLAN 8, 9.2 Parallel Query Test, 9.3 groups 4 ↔ 5, 11 Phase 4 완료 조건):
 * checks the recorded runs of perf/concurrency.py against the raw k6 summaries, the applied configuration, the
 * resource return after every run, and the measurements the execution-mode decision rests on. It reads evidence
 * only; producing it is perf/concurrency.py.
 */
@Tag("concurrency-evidence")
class Phase4ConcurrencyEvidenceTest {
    static final Path DIR = Path.of("docs/experiments/phase4");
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
        try (Stream<Path> files = Files.list(DIR.resolve("runs"))) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("[a-z-]+-g[45]-r[0-9]\\.json"))
                    .sorted().toList()) {
                runs.add(read(file));
            }
        }
        return runs;
    }

    static List<JsonNode> valid(String scenario, int group) throws IOException {
        return runs().stream().filter(r -> r.get("scenario").asString().equals(scenario)
                && r.get("group").asInt() == group && r.get("valid").asBoolean()).toList();
    }

    static double measure(JsonNode summary, String metric, String field) {
        JsonNode node = summary.get("metrics").get(metric + "{scenario:measure}");
        return node == null || node.get(field) == null ? 0 : node.get(field).asDouble();
    }

    static double lookups(JsonNode run, String key) {
        JsonNode node = run.get("counters_delta").get("lookups").get(key);
        return node == null ? 0 : node.asDouble();
    }

    @Test
    void everyCellHasItsValidRunsUnderTheCommonProtocol() throws IOException {
        for (int group : new int[] {4, 5}) {
            assertThat(valid("normal", group)).hasSizeGreaterThanOrEqualTo(REPS);
            assertThat(valid("review-delay", group)).hasSizeGreaterThanOrEqualTo(REPS);
            assertThat(valid("latency", group)).hasSizeGreaterThanOrEqualTo(1);
        }
        for (JsonNode run : runs()) {
            if (!run.get("valid").asBoolean()) {
                assertThat(run.get("reasons")).as("%s invalid runs name a reason", run.get("run")).isNotEmpty();
                continue;
            }
            JsonNode k6 = run.get("k6");
            assertThat(run.get("rate").asInt()).isEqualTo(110);
            assertThat(run.get("warmup_seconds").asInt()).isEqualTo(60);
            assertThat(run.get("measure_seconds").asInt()).isEqualTo(180);
            assertThat(k6.get("dropped").asDouble()).isZero();
            assertThat(k6.get("achieved_rate").asDouble()).isGreaterThanOrEqualTo(110 * 0.98);
            assertThat(k6.get("checks_rate").asDouble()).as("%s contract checks", run.get("run")).isEqualTo(1.0);
            assertThat(k6.get("status_other").asDouble()).isZero();
            assertThat(run.get("host").get("before").get("power").asString()).isEqualTo("AC");
            assertThat(run.get("circuit_offers_at_measure_start").asInt()).isZero();
            assertThat(run.get("config").get("detail_cache").asString()).isEqualTo("OFF");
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
            assertThat(k6.get("p50_ms").asDouble()).isEqualTo(measure(summary, "http_req_duration", "med"));
            assertThat(k6.get("p95_ms").asDouble()).isEqualTo(measure(summary, "http_req_duration", "p(95)"));
            assertThat(k6.get("p99_ms").asDouble()).isEqualTo(measure(summary, "http_req_duration", "p(99)"));
            assertThat(k6.get("offers_unknown").asDouble()).isEqualTo(measure(summary, "offers_unknown", "count"));
            assertThat(k6.get("reviews_unavailable").asDouble())
                    .isEqualTo(measure(summary, "reviews_unavailable", "count"));
        }
    }

    /** Only the execution mode differs: g4 never touches the executors, g5 runs every optional area on them. */
    @Test
    void theGroupsDifferOnlyInExecutionMode() throws IOException {
        for (JsonNode run : runs()) {
            if (!run.get("valid").asBoolean()) {
                continue;
            }
            JsonNode config = run.get("config");
            assertThat(config.get("profile").asString()).isEqualTo(run.get("group").asInt() == 4 ? "cg4" : "cg4,cg5");
            if (run.get("group").asInt() == 4) {
                assertThat(config.get("execution").asString()).isEqualTo("sequential");
                assertThat(run.get("counters_delta").get("lookups").size()).isZero();
                continue;
            }
            assertThat(config.get("execution").asString()).isEqualTo("parallel");
            double requests = run.get("counters_delta").get("server_detail_requests").asDouble();
            double reviewLookups = 0;
            for (var entry : run.get("counters_delta").get("lookups").properties()) {
                if (entry.getKey().startsWith("review|")) {
                    reviewLookups += entry.getValue().asDouble();
                }
            }
            // Every detail request that found its stay submits one review lookup; requests in flight at the two
            // snapshots differ by a handful.
            assertThat(reviewLookups).as(run.get("run").asString())
                    .isCloseTo(requests, org.assertj.core.data.Percentage.withPercentage(0.5));
        }
    }

    /** 11 Phase 4: no run leaves work, connections or permits behind (잔여 자원 검증). */
    @Test
    void everyRunReturnsItsResourcesAfterTheLoad() throws IOException {
        for (JsonNode run : runs()) {
            JsonNode drain = run.get("drain");
            assertThat(drain.get("idle").asBoolean()).as("%s drained", run.get("run")).isTrue();
            assertThat(drain.get("seconds_after_k6").asDouble()).isLessThan(30);
            JsonNode state = drain.get("state");
            assertThat(state.get("supplier_pool_leased").asDouble()).isZero();
            assertThat(state.get("hikari_active").asDouble()).isZero();
            assertThat(state.get("bulkhead_available").asDouble()).isEqualTo(state.get("bulkhead_max").asDouble());
            if (run.get("group").asInt() == 5) {
                for (String gauge : List.of("executor_review_active", "executor_review_queued",
                        "executor_supplier_active", "executor_supplier_queued")) {
                    assertThat(state.get(gauge).asDouble()).as("%s %s", run.get("run"), gauge).isZero();
                }
            }
        }
    }

    static double stat(List<JsonNode> runs, String field, boolean max) {
        var values = runs.stream().mapToDouble(r -> r.get("k6").get(field).asDouble());
        return max ? values.max().orElseThrow() : values.min().orElseThrow();
    }

    static double median(List<JsonNode> runs, String field) {
        double[] values = runs.stream().mapToDouble(r -> r.get("k6").get(field).asDouble()).sorted().toArray();
        return values[values.length / 2];
    }

    /**
     * Decision basis, normal load (review ≈ 1ms): the overlap has nothing to hide, so p50/p90/p99 stay within the
     * repetition spread (p95 sits on the 100/200ms supplier tier boundary and flips between runs in both groups),
     * while the parallel group carries more live threads.
     */
    @Test
    void normalLoadShowsNoGainBeyondTheSpreadButMoreThreads() throws IOException {
        List<JsonNode> g4 = valid("normal", 4);
        List<JsonNode> g5 = valid("normal", 5);
        for (String field : List.of("p50_ms", "p90_ms", "p99_ms")) {
            assertThat(Math.abs(median(g5, field) - median(g4, field))).as(field).isLessThan(2.0);
        }
        double g4Threads = g4.stream().mapToDouble(r -> r.get("saturation").get("jvm_live_threads_peak").asDouble())
                .max().orElseThrow();
        double g5Threads = g5.stream().mapToDouble(r -> r.get("saturation").get("jvm_live_threads_peak").asDouble())
                .min().orElseThrow();
        assertThat(g5Threads).isGreaterThan(g4Threads);
    }

    /** Decision basis, review delayed 100ms: every parallel run beats every sequential run by far more than the spread. */
    @Test
    void delayedReviewsOverlapWithTheSupplierInEveryRepetition() throws IOException {
        List<JsonNode> g4 = valid("review-delay", 4);
        List<JsonNode> g5 = valid("review-delay", 5);
        assertThat(stat(g5, "p50_ms", true)).isLessThan(stat(g4, "p50_ms", false) - 40);
        assertThat(stat(g5, "p90_ms", true)).isLessThan(stat(g4, "p90_ms", false) - 80);
        assertThat(stat(g5, "p99_ms", true)).isLessThan(stat(g4, "p99_ms", false) - 80);
    }

    /** A 2s supplier never reaches the review area: reviews stay available in both modes. */
    @Test
    void supplierLatencyStaysIsolatedFromReviews() throws IOException {
        for (int group : new int[] {4, 5}) {
            for (JsonNode run : valid("latency", group)) {
                assertThat(run.get("k6").get("reviews_unavailable").asDouble()).as(run.get("run").asString()).isZero();
                assertThat(run.get("k6").get("offers_available").asDouble()).isZero();
                if (group == 5) {
                    assertThat(lookups(run, "review|adopted")).isPositive();
                    assertThat(lookups(run, "review|rejected") + lookups(run, "review|timeout")).isZero();
                }
            }
        }
    }
}
