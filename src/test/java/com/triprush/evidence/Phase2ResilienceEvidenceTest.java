package com.triprush.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * phase2-resilience gate (PROJECT_PLAN 9.2-9.3, 11 Phase 2 완료 조건): checks the recorded comparison of groups 1-4,
 * the separate overall-deadline comparison and the recovery transitions against the raw k6 summaries and the sampled
 * circuit state. It reads evidence only; producing it is perf/resilience.py.
 */
@Tag("resilience-evidence")
class Phase2ResilienceEvidenceTest {
    static final Path DIR = Path.of("docs/experiments/phase2");
    static final JsonMapper JSON = JsonMapper.builder().build();
    /** Required cells and their minimum valid repetitions (9.1: 3 runs; 429/contract are classification runs). */
    static final Map<String, Integer> REQUIRED = Map.ofEntries(
            Map.entry("latency|g1", 3), Map.entry("latency|g2", 3), Map.entry("latency|g3", 3), Map.entry("latency|g4", 3),
            Map.entry("fail503|g1", 3), Map.entry("fail503|g2", 3), Map.entry("fail503|g3", 3), Map.entry("fail503|g4", 3),
            Map.entry("recovery|g3", 3), Map.entry("recovery|g4", 3), Map.entry("deadline|g1", 3),
            Map.entry("fail429|g1", 1), Map.entry("fail429|g2", 1), Map.entry("fail429|g3", 1), Map.entry("fail429|g4", 1),
            Map.entry("contract|g1", 1), Map.entry("contract|g2", 1), Map.entry("contract|g3", 1),
            Map.entry("contract|g4", 1));

    static JsonNode read(Path path) throws IOException {
        return JSON.readTree(Files.readString(path));
    }

    static String sha256(Path path) throws IOException, NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    static List<JsonNode> runs() throws IOException {
        List<JsonNode> runs = new ArrayList<>();
        try (Stream<Path> files = Files.list(DIR.resolve("runs"))) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches(".*-r[0-9]\\.json")).sorted().toList()) {
                runs.add(read(file));
            }
        }
        return runs;
    }

    static List<JsonNode> valid(String scenario, int group) throws IOException {
        return runs().stream().filter(r -> r.get("scenario").asString().equals(scenario)
                && r.get("group").asInt() == group && r.get("valid").asBoolean()).toList();
    }

    static double measureCount(JsonNode summary, String metric) {
        JsonNode node = summary.get("metrics").get(metric + "{scenario:measure}");
        return node == null || node.get("count") == null ? 0 : node.get("count").asDouble();
    }

    static long attempts(JsonNode run) {
        long total = 0;
        for (JsonNode value : run.get("counters_delta").get("attempts").values()) {
            total += value.asLong();
        }
        return total;
    }

    static long rejections(JsonNode run, String reason) {
        long total = 0;
        for (var entry : run.get("counters_delta").get("rejections").properties()) {
            if (entry.getKey().endsWith("|" + reason)) {
                total += entry.getValue().asLong();
            }
        }
        return total;
    }

    @Test
    void everyRequiredCellHasEnoughValidRuns() throws IOException {
        for (var cell : REQUIRED.entrySet()) {
            String[] key = cell.getKey().split("\\|");
            assertThat(valid(key[0], Integer.parseInt(key[1].substring(1)))).as(cell.getKey())
                    .hasSizeGreaterThanOrEqualTo(cell.getValue());
        }
        JsonNode results = read(DIR.resolve("results.json"));
        assertThat(results.get("rate").asInt()).isEqualTo(110);
        assertThat(results.get("warmup_seconds").asInt()).isEqualTo(60);
        assertThat(results.get("measure_seconds").asInt()).isEqualTo(180);
    }

    @Test
    void recordsMatchTheRawK6Summaries() throws Exception {
        for (JsonNode run : runs()) {
            Path summaryPath = DIR.resolve(run.get("summary_file").asString());
            assertThat(sha256(summaryPath)).as("%s summary hash", run.get("run")).isEqualTo(run.get("summary_sha256").asString());
            JsonNode summary = read(summaryPath);
            JsonNode k6 = run.get("k6");
            assertThat(k6.get("requests").asDouble()).isEqualTo(measureCount(summary, "http_reqs"));
            assertThat(k6.get("dropped").asDouble()).isEqualTo(measureCount(summary, "dropped_iterations"));
            assertThat(k6.get("p95_ms").asDouble()).isEqualTo(
                    summary.get("metrics").get("http_req_duration{scenario:measure}").get("p(95)").asDouble());
            for (String outcome : List.of("offers_available", "offers_sold_out", "offers_unknown", "status_503_stay")) {
                assertThat(k6.get(outcome).asDouble()).as("%s %s", run.get("run"), outcome)
                        .isEqualTo(measureCount(summary, outcome));
            }
        }
    }

    @Test
    void validRunsHitTheRateWithoutDropsAndReleaseEveryResource() throws IOException {
        for (JsonNode run : runs()) {
            if (!run.get("valid").asBoolean()) {
                assertThat(run.get("reasons")).as("%s invalid runs name a reason", run.get("run")).isNotEmpty();
                continue;
            }
            JsonNode k6 = run.get("k6");
            assertThat(k6.get("dropped").asDouble()).isZero();
            assertThat(k6.get("achieved_rate").asDouble()).isGreaterThanOrEqualTo(110 * 0.98);
            assertThat(k6.get("checks_rate").asDouble()).as("%s contract checks", run.get("run")).isEqualTo(1.0);
            assertThat(run.get("drain").get("idle").asBoolean()).as("%s pool/permits/threads drained", run.get("run"))
                    .isTrue();
            assertThat(run.get("fault_events")).isNotEmpty();
            if (run.get("group").asInt() >= 3) {
                assertThat(run.get("circuit_offers_at_measure_start").asInt()).as("%s CLOSED at measure start",
                        run.get("run")).isZero();
            }
        }
    }

    @Test
    void failingSupplierNeverYieldsAPriceOrSoldOut() throws IOException {
        for (String scenario : List.of("fail503", "fail429", "contract")) {
            for (int group = 1; group <= 4; group++) {
                for (JsonNode run : valid(scenario, group)) {
                    assertThat(run.get("k6").get("offers_available").asDouble()).as(run.get("run").asString()).isZero();
                    assertThat(run.get("k6").get("offers_sold_out").asDouble()).as(run.get("run").asString()).isZero();
                }
            }
        }
    }

    @Test
    void guardsChangeOnlyTheirOwnGroups() throws IOException {
        for (String scenario : List.of("latency", "fail503", "fail429", "contract")) {
            for (int group = 1; group <= 2; group++) {
                for (JsonNode run : valid(scenario, group)) {
                    assertThat(rejections(run, "circuit_open") + rejections(run, "bulkhead_full"))
                            .as("%s has no guard", run.get("run")).isZero();
                }
            }
            for (int group = 3; group <= 4; group++) {
                for (JsonNode run : valid(scenario, group)) {
                    assertThat(rejections(run, "circuit_open")).as("%s circuit blocks calls", run.get("run")).isPositive();
                }
            }
        }
    }

    @Test
    void openCircuitCutsPhysicalSupplierCallsUnderFailure() throws IOException {
        long baseline = valid("fail503", 1).stream().mapToLong(Phase2ResilienceEvidenceTest::attempts).min().orElseThrow();
        for (int group = 3; group <= 4; group++) {
            for (JsonNode run : valid("fail503", group)) {
                assertThat(attempts(run)).as("%s vs group 1 minimum %d", run.get("run"), baseline)
                        .isLessThan(baseline / 2);
            }
        }
    }

    @Test
    void recoveryOpensClosesAndReopensWithTheFaultTimeline() throws IOException {
        for (int group = 3; group <= 4; group++) {
            for (JsonNode run : valid("recovery", group)) {
                List<String> actions = new ArrayList<>();
                List<Double> at = new ArrayList<>();
                run.get("fault_events").forEach(e -> {
                    actions.add(e.get("action").asString());
                    at.add(e.get("offset_actual_s").asDouble());
                });
                assertThat(actions).containsExactly("fail503", "clear", "fail503");
                List<JsonNode> timeline = new ArrayList<>();
                run.get("circuit_offers_timeline").forEach(timeline::add);
                assertThat(stateAfter(timeline, at.get(0), at.get(1))).as("%s OPEN during first fault", run.get("run"))
                        .contains("OPEN");
                assertThat(stateAfter(timeline, at.get(1), at.get(2))).as("%s CLOSED after recovery", run.get("run"))
                        .contains("CLOSED");
                assertThat(stateAfter(timeline, at.get(2), Double.MAX_VALUE)).as("%s OPEN after relapse", run.get("run"))
                        .contains("OPEN");
                JsonNode transitions = run.get("counters_delta").get("transitions");
                assertThat(transitions.get("offers|HALF_OPEN|CLOSED").asInt()).isPositive();
                assertThat(transitions.get("offers|OPEN|HALF_OPEN").asInt()).isPositive();
                assertThat(run.get("k6").get("offers_available").asDouble()).as("prices return once recovered")
                        .isPositive();
            }
        }
    }

    static List<String> stateAfter(List<JsonNode> timeline, double from, double to) {
        return timeline.stream().filter(s -> s.get("offset_s").asDouble() >= from && s.get("offset_s").asDouble() < to)
                .map(s -> s.get("state").asString()).toList();
    }

    @Test
    void deadlineComparisonChangesOnlyTheOverallDeadline() throws IOException {
        for (JsonNode run : valid("deadline", 1)) {
            assertThat(run.get("config").get("detail_overall").asString()).isEqualTo("1000ms");
            assertThat(run.get("config").get("profile").asString()).isEqualTo("(default)");
            // Late valid answers are dropped instead of adopted: no price arrives after the 1s deadline.
            assertThat(run.get("k6").get("offers_available").asDouble()).as(run.get("run").asString()).isZero();
        }
        for (JsonNode run : valid("latency", 1)) {
            assertThat(run.get("config").get("detail_overall").asString()).isEqualTo("5s");
            assertThat(run.get("config").get("profile").asString()).isEqualTo("(default)");
        }
    }
}
