package com.triprush.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.assertj.core.data.Offset;
import org.assertj.core.data.Percentage;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * phase5-performance gate evidence (PROJECT_PLAN 9.1-9.5, 11 Phase 5 완료 조건, 14.4 "유효한 유입률과 상태별 분모·원시
 * 자료"): checks the recorded runs of perf/performance.py against the raw k6 summaries and Prometheus answers, the
 * fixed validity rules, the per-state denominators, the agreement of the app's outcome counters with k6, the
 * recovery transitions, the resource return, the Grafana dashboard queries and the recorded verdicts. Target misses
 * are allowed (recorded as REJECTED hypotheses); contract violations and unreproducible records are not. It reads
 * evidence only; producing it is perf/performance.py.
 */
@Tag("performance-evidence")
class Phase5PerformanceEvidenceTest {
    static final Path DIR = Path.of("docs/experiments/phase5");
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final int REPS = 3;
    static final int RATE = 110;
    static final List<String> SCENARIOS = List.of("normal", "latency", "stress", "spike", "recheck", "mix");
    static final Map<String, Set<String>> STAGES = Map.of(
            "normal", Set.of("measure"), "latency", Set.of("measure"), "recheck", Set.of("measure"),
            "stress", Set.of("s1", "s2", "s3"), "spike", Set.of("base", "spike", "post", "tail"),
            "mix", Set.of("measure_detail", "measure_recheck"));
    static final List<String> DETAIL_STATES = List.of("status_200", "status_503_stay", "status_other");
    static final List<String> RECHECK_STATES = List.of("recheck_confirmed", "recheck_price_changed", "recheck_sold_out",
            "recheck_price_check_unavailable", "recheck_stay_not_found", "recheck_stay_data_unavailable",
            "recheck_invalid", "recheck_other");

    static JsonNode read(Path path) throws IOException {
        return JSON.readTree(Files.readString(path));
    }

    static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    static List<JsonNode> runs() throws IOException {
        List<JsonNode> runs = new ArrayList<>();
        try (Stream<Path> files = Files.list(DIR.resolve("runs"))) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("[a-z]+-r[0-9]\\.json")).sorted()
                    .toList()) {
                runs.add(read(file));
            }
        }
        return runs;
    }

    static List<JsonNode> runs(String scenario) throws IOException {
        return runs().stream().filter(r -> r.get("scenario").asString().equals(scenario))
                .sorted((a, b) -> Integer.compare(a.get("rep").asInt(), b.get("rep").asInt())).toList();
    }

    static List<JsonNode> valid(String scenario) throws IOException {
        return runs(scenario).stream().filter(r -> r.get("valid").asBoolean()).toList();
    }

    static double sub(JsonNode summary, String metric, String stage, String field) {
        JsonNode node = summary.get("metrics").get(metric + "{scenario:" + stage + "}");
        return node == null || node.get(field) == null ? 0 : node.get(field).asDouble();
    }

    static double counter(JsonNode run, String group, String key) {
        JsonNode node = run.get("counters_delta").get(group).get(key);
        return node == null ? 0 : node.asDouble();
    }

    static double sumWithPrefix(JsonNode run, String group, String prefix) {
        double total = 0;
        for (var entry : run.get("counters_delta").get(group).properties()) {
            if (entry.getKey().startsWith(prefix)) {
                total += entry.getValue().asDouble();
            }
        }
        return total;
    }

    static Set<String> names(JsonNode node) {
        Set<String> out = new HashSet<>();
        node.properties().forEach(e -> out.add(e.getKey()));
        return out;
    }

    /** 9.1 protocol and the validity rules fixed in README before the campaign. */
    @Test
    void everyScenarioHasItsValidRunsUnderTheFixedProtocol() throws IOException {
        for (String scenario : SCENARIOS) {
            assertThat(valid(scenario)).as(scenario).hasSizeGreaterThanOrEqualTo(REPS);
        }
        for (JsonNode run : runs()) {
            String id = run.get("run").asString();
            if (!run.get("valid").asBoolean()) {
                assertThat(run.get("reasons")).as("%s invalid runs name a reason", id).isNotEmpty();
                continue;
            }
            assertThat(run.get("reasons")).isEmpty();
            assertThat(run.get("rate").asInt()).isEqualTo(RATE);
            assertThat(run.get("warmup_seconds").asInt()).isEqualTo(60);
            assertThat(run.get("k6_exit").asInt()).isZero();
            assertThat(run.get("host").get("before").get("power").asString()).as(id).isEqualTo("AC");
            assertThat(run.get("host").get("before").has("smoke")).as("%s is not a smoke run", id).isFalse();
            JsonNode config = run.get("config");
            assertThat(config.get("profile").asString()).isEqualTo("cg4");
            assertThat(config.get("execution").asString()).isEqualTo("sequential");
            assertThat(config.get("detail_cache").asString()).isEqualTo("ON");
            assertThat(config.get("detail_overall").asString()).isEqualTo("1000ms");
            assertThat(config.get("price_check_overall").asString()).isEqualTo("850ms");
            assertThat(config.get("supplier_stage").asString()).isEqualTo("550ms");
            assertThat(run.get("prometheus").get("up_all_1").asBoolean()).as("%s scraped", id).isTrue();
            assertThat(run.get("generator").get("limited").asBoolean()).isFalse();
            String scenario = run.get("scenario").asString();
            assertThat(names(run.get("stages"))).isEqualTo(STAGES.get(scenario));
            for (var entry : run.get("stages").properties()) {
                JsonNode k6 = entry.getValue().get("k6");
                assertThat(k6.get("checks_rate").asDouble()).as("%s %s contract", id, entry.getKey()).isEqualTo(1.0);
                boolean enforced = !Set.of("stress", "spike").contains(scenario)
                        || Set.of("s1", "base").contains(entry.getKey());
                if (enforced) {
                    assertThat(k6.get("dropped").asDouble()).as("%s %s dropped", id, entry.getKey()).isZero();
                    assertThat(k6.get("achieved_rate").asDouble())
                            .isGreaterThanOrEqualTo(k6.get("target_rate").asDouble() * 0.98);
                }
            }
        }
    }

    /** Raw data: every recorded number comes from the hashed k6 summary and Prometheus answer of its run. */
    @Test
    void recordsMatchTheRawK6SummariesAndPrometheusAnswers() throws Exception {
        List<String> states = new ArrayList<>(DETAIL_STATES);
        states.addAll(RECHECK_STATES);
        states.addAll(List.of("offers_available", "offers_sold_out", "offers_unknown"));
        for (JsonNode run : runs()) {
            String id = run.get("run").asString();
            Path summaryPath = DIR.resolve(run.get("summary_file").asString());
            assertThat(sha256(summaryPath)).as("%s summary hash", id).isEqualTo(run.get("summary_sha256").asString());
            Path promPath = DIR.resolve(run.get("prometheus").get("file").asString());
            assertThat(sha256(promPath)).as("%s prometheus hash", id)
                    .isEqualTo(run.get("prometheus").get("sha256").asString());
            JsonNode summary = read(summaryPath);
            for (var entry : run.get("stages").properties()) {
                String stage = entry.getKey();
                JsonNode k6 = entry.getValue().get("k6");
                assertThat(k6.get("started").asDouble()).isEqualTo(sub(summary, "iterations", stage, "count"));
                assertThat(k6.get("dropped").asDouble()).isEqualTo(sub(summary, "dropped_iterations", stage, "count"));
                assertThat(k6.get("p95_ms").asDouble()).isEqualTo(sub(summary, "http_req_duration", stage, "p(95)"));
                assertThat(k6.get("p99_ms").asDouble()).isEqualTo(sub(summary, "http_req_duration", stage, "p(99)"));
                for (String state : states) {
                    assertThat(k6.get(state).asDouble()).as("%s %s %s", id, stage, state)
                            .isEqualTo(sub(summary, state, stage, "count"));
                }
            }
            JsonNode prom = read(promPath);
            assertThat(prom.get("up").get("status").asString()).isEqualTo("success");
            assertThat(prom.get("up").get("data").get("result")).isNotEmpty();
        }
    }

    /** 9.4: every started request ends in exactly one state; ratios are recomputed from those counts. */
    @Test
    void statesPartitionTheStartedRequestsAndRatiosUseThemAsDenominator() throws IOException {
        for (JsonNode run : runs()) {
            for (var entry : run.get("stages").properties()) {
                String where = run.get("run").asString() + " " + entry.getKey();
                JsonNode stage = entry.getValue();
                JsonNode k6 = stage.get("k6");
                JsonNode ratios = stage.get("ratios");
                double started = k6.get("started").asDouble();
                assertThat(ratios.get("denominator_started").asDouble()).isEqualTo(started);
                if (stage.get("kind").asString().equals("detail")) {
                    double states = DETAIL_STATES.stream().mapToDouble(s -> k6.get(s).asDouble()).sum();
                    assertThat(states).as(where).isEqualTo(started);
                    double offers = k6.get("offers_available").asDouble() + k6.get("offers_sold_out").asDouble()
                            + k6.get("offers_unknown").asDouble();
                    assertThat(offers).as("%s offer states of 200", where).isEqualTo(k6.get("status_200").asDouble());
                    assertThat(ratios.get("http_success_rate").asDouble())
                            .isCloseTo(k6.get("status_200").asDouble() / started, Offset.offset(1e-6));
                    assertThat(ratios.get("valid_price_rate").asDouble())
                            .isCloseTo(k6.get("offers_available").asDouble() / started, Offset.offset(1e-6));
                    assertThat(ratios.get("offer_state_known_rate").asDouble()).isCloseTo(
                            (k6.get("offers_available").asDouble() + k6.get("offers_sold_out").asDouble()) / started,
                            Offset.offset(1e-6));
                } else {
                    double states = RECHECK_STATES.stream().mapToDouble(s -> k6.get(s).asDouble()).sum();
                    assertThat(states).as(where).isEqualTo(started);
                    assertThat(k6.get("recheck_other").asDouble()).as(where).isZero();
                    for (String state : RECHECK_STATES) {
                        assertThat(ratios.get(state + "_rate").asDouble()).as("%s %s", where, state)
                                .isCloseTo(k6.get(state).asDouble() / started, Offset.offset(1e-6));
                    }
                }
            }
        }
    }

    /**
     * The new app counters agree with the client view over the measure window (snapshot at the measure start, read at
     * k6 exit; requests in flight at the two reads differ by a handful).
     */
    @Test
    void appOutcomeCountersAgreeWithK6() throws IOException {
        for (JsonNode run : runs()) {
            if (!run.get("valid").asBoolean()) {
                continue;
            }
            double detail200 = 0;
            double detailUnknown = 0;
            double recheckConfirmed = 0;
            double recheckStarted = 0;
            for (var entry : run.get("stages").properties()) {
                JsonNode k6 = entry.getValue().get("k6");
                if (entry.getValue().get("kind").asString().equals("detail")) {
                    detail200 += k6.get("status_200").asDouble();
                    detailUnknown += k6.get("offers_unknown").asDouble();
                } else {
                    recheckConfirmed += k6.get("recheck_confirmed").asDouble();
                    recheckStarted += k6.get("started").asDouble();
                }
            }
            String id = run.get("run").asString();
            if (detail200 > 0) {
                assertThat(sumWithPrefix(run, "detail_responses", "FOUND|")).as("%s FOUND", id)
                        .isCloseTo(detail200, Percentage.withPercentage(0.5));
                assertThat(sumWithPrefix(run, "detail_responses", "FOUND|UNKNOWN|")).as("%s UNKNOWN", id)
                        .isCloseTo(detailUnknown, Offset.offset(Math.max(5, detailUnknown * 0.005)));
            }
            if (recheckStarted > 0) {
                double results = 0;
                for (var entry : run.get("counters_delta").get("price_check_results").properties()) {
                    results += entry.getValue().asDouble();
                }
                assertThat(results).as("%s price-check results", id)
                        .isCloseTo(recheckStarted, Percentage.withPercentage(0.5));
                assertThat(counter(run, "price_check_results", "CONFIRMED")).as("%s CONFIRMED", id)
                        .isCloseTo(recheckConfirmed, Offset.offset(Math.max(5, recheckConfirmed * 0.005)));
            }
        }
    }

    /**
     * 6.3 / RESILIENCE_POLICY: a confirmation or a price only comes from a successful physical supplier call; nothing
     * is sold out or price-changed (the fixture price and inventory never change).
     */
    @Test
    void confirmationsAndPricesOnlyComeFromSuccessfulSupplierCalls() throws IOException {
        for (JsonNode run : runs()) {
            String id = run.get("run").asString();
            // The supplier success is counted before the outcome, so a call in flight at the measure-start
            // snapshot can add its outcome alone; the shared bulkhead (12 permits) bounds those calls.
            assertThat(counter(run, "price_check_results", "CONFIRMED")).as(id)
                    .isLessThanOrEqualTo(counter(run, "attempts", "recheck|success") + 12);
            assertThat(counter(run, "price_check_results", "SOLD_OUT")).as(id).isZero();
            assertThat(counter(run, "price_check_results", "PRICE_CHANGED")).as(id).isZero();
            assertThat(sumWithPrefix(run, "detail_responses", "FOUND|AVAILABLE|")).as(id)
                    .isLessThanOrEqualTo(counter(run, "attempts", "offers|success")
                            + sumWithPrefix(run, "detail_responses", "FOUND|AVAILABLE|") * 0.005 + 5);
        }
    }

    /** 9.2 Recovery: each operation closes after the fault clears and opens again on the re-fault. */
    @Test
    void recoveryRunsCloseAfterTheClearAndReopenOnTheRefault() throws IOException {
        JsonNode results = read(DIR.resolve("results.json"));
        for (String scenario : List.of("recheck", "mix")) {
            JsonNode cell = results.get("cells").get(scenario);
            List<String> operations = scenario.equals("mix") ? List.of("offers", "recheck") : List.of("recheck");
            for (int i = 0; i < cell.get("runs").size(); i++) {
                if (!cell.get("reasons").get(i).isEmpty()) {
                    continue;
                }
                for (String operation : operations) {
                    JsonNode op = cell.get("recovery").get(i).get(operation);
                    String where = cell.get("runs").get(i).asString() + " " + operation;
                    // OPEN wait 10s + 2s sampling: a HALF_OPEN probe reaches the healthy supplier within one wait.
                    assertThat(op.get("closed_after_clear_s").asDouble()).as(where).isBetween(0.0, 12.5);
                    assertThat(op.get("open_after_refault_s").asDouble()).as(where).isBetween(0.0, 12.5);
                }
            }
        }
        for (JsonNode run : valid("mix")) {
            assertThat(counter(run, "transitions", "offers|CLOSED|OPEN")).isGreaterThanOrEqualTo(2);
            assertThat(counter(run, "transitions", "recheck|CLOSED|OPEN")).isGreaterThanOrEqualTo(2);
        }
    }

    /** 11 Phase 5: no run leaves work, connections or permits behind once the load stops. */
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
        }
    }

    /** Dashboard: Grafana is healthy, serves the provisioned board, and every panel query answers without error. */
    @Test
    void theProvisionedDashboardAnswersEveryPanelFromPrometheus() throws IOException {
        JsonNode check = read(DIR.resolve("dashboard-check.json"));
        assertThat(check.get("health").get("database").asString()).isEqualTo("ok");
        assertThat(check.get("dashboard").get("uid").asString()).isEqualTo("triprush-phase5");
        JsonNode board = read(Path.of("perf/observability/grafana/dashboards/triprush.json"));
        int timeseries = 0;
        for (JsonNode panel : board.get("panels")) {
            if (panel.get("type").asString().equals("timeseries")) {
                timeseries++;
            }
        }
        assertThat(check.get("panels")).hasSize(timeseries);
        // The executor panels only have series in the parallel group (cg5); the campaign runs the sequential one.
        Set<String> parallelOnly = Set.of("선택 영역 Executor (병렬 비교군)", "선택 영역 결과 (area, result)");
        for (JsonNode panel : check.get("panels")) {
            boolean data = false;
            for (JsonNode target : panel.get("targets")) {
                assertThat(target.get("error") == null || target.get("error").isNull())
                        .as("%s %s", panel.get("title"), target.get("refId")).isTrue();
                data |= target.get("points").asInt() > 0;
            }
            if (!parallelOnly.contains(panel.get("title").asString())) {
                assertThat(data).as("panel %s has data", panel.get("title")).isTrue();
            }
        }
    }

    /** 9.5: recorded verdicts follow from the per-run values with the fixed limits (p95 never averaged). */
    @Test
    void hypothesisVerdictsFollowFromTheValidRuns() throws IOException {
        JsonNode hypotheses = read(DIR.resolve("results.json")).get("hypotheses");
        for (String name : List.of("normal_detail_p95_le_500ms", "normal_http_success_ge_99_9pct",
                "normal_valid_price_ge_99pct", "normal_dropped_zero", "latency_detail_p95_le_1000ms",
                "hotkey_hit_rate_ge_90pct")) {
            assertThat(hypotheses.has(name)).as(name).isTrue();
        }
        for (var entry : hypotheses.properties()) {
            JsonNode h = entry.getValue();
            List<Double> values = new ArrayList<>();
            h.get("values_valid_runs").forEach(v -> values.add(v.asDouble()));
            assertThat(values).as(entry.getKey()).hasSizeGreaterThanOrEqualTo(REPS);
            double limit = h.get("limit").asDouble();
            boolean le = h.get("op").asString().equals("le");
            boolean holds = values.stream().allMatch(v -> le ? v <= limit : v >= limit);
            assertThat(h.get("verdict").asString()).as(entry.getKey()).isEqualTo(holds ? "SUPPORTED" : "REJECTED");
        }
    }

    /** 9.2 Stress/Spike verdicts are recomputed from the stage records with the fixed rules. */
    @Test
    void stressAndSpikeVerdictsFollowFromTheStageRecords() throws IOException {
        JsonNode results = read(DIR.resolve("results.json"));
        JsonNode rules = results.get("rules");
        List<JsonNode> stressRuns = runs("stress");
        for (int i = 0; i < stressRuns.size(); i++) {
            JsonNode run = stressRuns.get(i);
            String first = null;
            for (String stage : List.of("s1", "s2", "s3")) {
                JsonNode s = run.get("stages").get(stage);
                boolean unstable = !s.get("saturated").isEmpty() || s.get("k6").get("dropped").asDouble() > 0
                        || s.get("k6").get("achieved_rate").asDouble()
                        < s.get("k6").get("target_rate").asDouble() * rules.get("rate_tolerance").asDouble();
                if (unstable) {
                    first = stage;
                    break;
                }
            }
            JsonNode recorded = results.get("cells").get("stress").get("stress_first_saturation").get(i)
                    .get("first_unstable_stage");
            assertThat(recorded.isNull() ? null : recorded.asString()).as(run.get("run").asString()).isEqualTo(first);
        }
        JsonNode rule = rules.get("spike_tail");
        List<JsonNode> spikeRuns = runs("spike");
        for (int i = 0; i < spikeRuns.size(); i++) {
            JsonNode run = spikeRuns.get(i);
            JsonNode base = run.get("stages").get("base");
            JsonNode tail = run.get("stages").get("tail");
            double baseP95 = base.get("k6").get("p95_ms").asDouble();
            double limit = Math.max(baseP95 * rule.get("p95_factor").asDouble(),
                    baseP95 + rule.get("p95_slack_ms").asDouble());
            double slack = rule.get("pending_share_slack").asDouble();
            boolean recovered = tail.get("k6").get("p95_ms").asDouble() <= limit
                    && tail.get("resources").get("tomcat_busy_median").asDouble()
                    <= base.get("resources").get("tomcat_busy_peak").asDouble() + rule.get("busy_slack").asDouble()
                    && tail.get("resources").get("hikari_pending_share").asDouble()
                    <= base.get("resources").get("hikari_pending_share").asDouble() + slack
                    && tail.get("resources").get("supplier_pool_pending_share").asDouble()
                    <= base.get("resources").get("supplier_pool_pending_share").asDouble() + slack
                    && tail.get("k6").get("dropped").asDouble() == 0;
            JsonNode recorded = results.get("cells").get("spike").get("spike_tail").get(i);
            assertThat(recorded.get("recovered").asBoolean()).as(run.get("run").asString()).isEqualTo(recovered);
        }
    }
}
