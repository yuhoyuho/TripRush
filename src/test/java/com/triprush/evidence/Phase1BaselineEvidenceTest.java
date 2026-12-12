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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * phase1-baseline gate (PROJECT_PLAN 9.1-9.2, 11 Phase 1 완료 조건): checks the recorded R exploration and the
 * sequential safe baseline against the raw k6 summaries. It reads evidence only; producing it is perf/baseline.py.
 */
@Tag("baseline")
class Phase1BaselineEvidenceTest {
    static final Path DIR = Path.of("docs/experiments/phase1");
    static final JsonMapper JSON = JsonMapper.builder().build();

    static JsonNode read(String relative) throws IOException {
        return JSON.readTree(Files.readString(DIR.resolve(relative)));
    }

    static String sha256(Path path) throws IOException, NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    static JsonNode measure(JsonNode summary, String metric) {
        return summary.get("metrics").get(metric + "{scenario:measure}");
    }

    @Test
    void rIsTheLastStableStepOfTheExploration() throws IOException {
        JsonNode exploration = read("r-exploration/exploration.json");
        JsonNode rule = exploration.get("rule");
        assertThat(rule.get("start").asInt()).isEqualTo(10);
        assertThat(rule.get("increment").asInt()).isEqualTo(10);
        List<JsonNode> steps = new ArrayList<>();
        exploration.get("steps").forEach(steps::add);
        assertThat(steps).isNotEmpty();
        int r = exploration.get("R").asInt();
        for (int i = 0; i < steps.size(); i++) {
            JsonNode step = steps.get(i);
            assertThat(step.get("rate").asInt()).as("contiguous steps").isEqualTo(10 + 10 * i);
            boolean stable = step.get("stable").asBoolean();
            assertThat(stable).as("stable flag matches reasons at %s", step.get("rate"))
                    .isEqualTo(step.get("reasons").isEmpty());
            if (step.get("rate").asInt() <= r) {
                assertThat(stable).as("every step up to R is stable").isTrue();
                assertThat(step.get("k6").get("dropped").asDouble()).isZero();
                assertThat(step.get("k6").get("failed_rate").asDouble()).isZero();
            }
        }
        JsonNode last = steps.get(steps.size() - 1);
        if (exploration.get("cap_reached").asBoolean()) {
            assertThat(last.get("rate").asInt()).isEqualTo(r);
        } else {
            assertThat(last.get("stable").asBoolean()).as("exploration stops at the first unstable step").isFalse();
            assertThat(last.get("rate").asInt()).isEqualTo(r + 10);
            assertThat(exploration.get("first_unstable").get("rate").asInt()).isEqualTo(r + 10);
        }
    }

    @Test
    void baselineHasThreeValidRunsAtRMatchingTheRawSummaries() throws Exception {
        JsonNode manifest = read("baseline.json");
        JsonNode exploration = read("r-exploration/exploration.json");
        int r = manifest.get("R").asInt();
        assertThat(manifest.get("R_from_exploration").asInt()).isEqualTo(exploration.get("R").asInt());
        // A lower R is allowed only with every rejected attempt recorded.
        assertThat(r).isEqualTo(exploration.get("R").asInt() - 10 * manifest.get("rejected_attempts").size());
        assertThat(manifest.get("valid").asBoolean()).isTrue();
        assertThat(manifest.get("runs")).hasSize(3);
        List<Double> p95 = new ArrayList<>();
        for (JsonNode run : manifest.get("runs")) {
            assertThat(run.get("rate").asInt()).isEqualTo(r);
            assertThat(run.get("warmup_seconds").asInt()).isEqualTo(60);
            assertThat(run.get("measure_seconds").asInt()).isEqualTo(180);
            assertThat(run.get("valid").asBoolean()).isTrue();
            assertThat(run.get("k6_exit").asInt()).isZero();
            assertThat(run.get("reasons")).isEmpty();

            Path summaryPath = DIR.resolve(run.get("summary_file").asString());
            assertThat(sha256(summaryPath)).isEqualTo(run.get("summary_sha256").asString());
            JsonNode summary = JSON.readTree(Files.readString(summaryPath));
            double iterations = measure(summary, "iterations").get("count").asDouble();
            assertThat(iterations / 180).as("achieved fixed arrival rate").isGreaterThanOrEqualTo(r * 0.98);
            JsonNode dropped = measure(summary, "dropped_iterations");
            assertThat(dropped == null ? 0 : dropped.get("count").asDouble()).isZero();
            assertThat(measure(summary, "http_req_failed").get("value").asDouble()).isZero();
            assertThat(measure(summary, "checks").get("value").asDouble()).isEqualTo(1.0);
            // Partial responses are valid (5.1) but must stay rare at R (9.4 부분 응답률).
            assertThat(measure(summary, "partial_responses").get("value").asDouble()).isLessThanOrEqualTo(0.001);
            double summaryP95 = measure(summary, "http_req_duration").get("p(95)").asDouble();
            assertThat(run.get("k6").get("p95_ms").asDouble()).isEqualTo(summaryP95);
            p95.add(summaryP95);

            // Sequential detail with cache OFF: at most one supplier attempt (no retry) and two SELECTs (stay, review)
            // per request. Counters span warm-up + measurement, and warm-up requests failed locally right after the
            // app restart make no supplier call, so the ratio may sit slightly below 1 but never above it.
            assertThat(run.get("per_request").get("supplier_attempts").asDouble()).isBetween(0.99, 1.0);
            assertThat(run.get("per_request").get("mysql_selects").asDouble()).isBetween(1.99, 2.0);
            double totalRequests = run.get("k6_total_requests").asDouble();
            assertThat(run.get("counters_delta").get("supplier_attempts").asDouble())
                    .as("every measured request reached the supplier once").isGreaterThanOrEqualTo(iterations)
                    .isLessThanOrEqualTo(totalRequests);
            assertThat(run.get("saturation").get("reasons")).isEmpty();
        }
        JsonNode aggregate = manifest.get("aggregate");
        List<Double> recorded = new ArrayList<>();
        aggregate.get("p95_ms_per_run").forEach(v -> recorded.add(v.asDouble()));
        assertThat(recorded).containsExactlyElementsOf(p95);
        List<Double> sorted = p95.stream().sorted().toList();
        assertThat(aggregate.get("p95_ms_median").asDouble()).isEqualTo(sorted.get(1));
    }

    @Test
    void environmentIsPinnedAndMatchesTheExperimentProfile() throws IOException {
        JsonNode env = read("environment.json");
        JsonNode containers = env.get("containers");
        for (String service : List.of("app", "mysql", "wiremock")) {
            assertThat(containers.get(service).get("image").asString()).as(service).contains("@sha256:");
        }
        assertThat(containers.get("app").get("cpus").asDouble()).isEqualTo(2.0);
        assertThat(containers.get("app").get("memory_bytes").asLong()).isEqualTo(1L << 30);
        assertThat(containers.get("mysql").get("cpus").asDouble()).isEqualTo(1.0);
        assertThat(containers.get("mysql").get("memory_bytes").asLong()).isEqualTo(1L << 30);
        assertThat(containers.get("wiremock").get("cpus").asDouble()).isEqualTo(1.0);
        assertThat(containers.get("wiremock").get("memory_bytes").asLong()).isEqualTo(512L << 20);
        assertThat(env.get("app_config").get("detail_cache").asString()).isEqualTo("OFF");
        assertThat(env.get("app_config").get("circuit_breaker").asString()).isEqualTo("OFF");
        assertThat(env.get("app_config").get("bulkhead").asString()).isEqualTo("OFF");
        JsonNode seed = read("seed-manifest.json");
        assertThat(seed.get("stays").get("total").asInt()).isEqualTo(20_000);
        assertThat(seed.get("review_summaries").get("total").asInt()).isEqualTo(16_000);
        assertThat(seed.get("seed").asInt()).isEqualTo(env.get("seed").get("seed").asInt());
    }
}
