package com.triprush.evidence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * phase6-reproduction gate evidence (PROJECT_PLAN 11 Phase 6 "새 환경에서 Compose 실행, 핵심 API와 장애 재현, 해당 커밋의
 * 전체 필수 회귀 및 대표 성능 시나리오 재실행", 14.4): checks docs/experiments/phase6/reproduction.json written by
 * perf/reproduction.py. The reproduced commit must still be the current code (SHA-256 of every code input), the clone
 * must have started empty, every required gate of that commit must have passed with the copied JUnit XML, the
 * representative Phase 5 scenarios must reach the same verdicts, the API contract and fault checks must hold, the
 * stack must be gone afterwards, and the portfolio documents must link only to files that exist. It reads evidence
 * only; producing it is perf/reproduction.py.
 */
@Tag("reproduction-evidence")
class Phase6ReproductionEvidenceTest {
    static final Path DIR = Path.of("docs/experiments/phase6");
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final List<String> GATES = List.of("unit", "integration", "critical", "phase0-fixtures", "phase1-baseline",
            "phase2-resilience", "phase3-cache", "phase4-concurrency", "phase5-performance");
    static final List<String> CODE_INPUTS = List.of("src", "perf", "scripts/verification", "spikes", "gradle",
            "gradlew", "build.gradle", "settings.gradle", "gradle.lockfile");
    static final Set<String> PHASE6_FILES = Set.of("perf/reproduction.py", "scripts/verification/phase6-reproduction",
            "src/test/java/com/triprush/evidence/Phase6ReproductionEvidenceTest.java");
    static final List<String> LIVE_CHECKS = List.of("detail_available", "detail_invalid_guests", "detail_invalid_dates",
            "detail_stay_not_found", "price_check_confirmed", "price_check_price_changed",
            "price_check_invalid_request", "fault_supplier_503_detail_partial",
            "fault_supplier_503_price_check_unavailable", "fault_supplier_recovery_closed",
            "fault_supplier_latency_deadline", "fault_latency_recovery_closed", "fault_db_down_stay_data_unavailable",
            "fault_db_recovery", "prometheus_scrapes_app", "grafana_dashboard_provisioned");
    static final List<String> DOCS = List.of("README.md", "docs/REPRODUCTION.md", "docs/PERFORMANCE_REPORT.md",
            "docs/AI_REVIEW.md", "docs/ARCHITECTURE.md", "docs/experiments/phase6/README.md");

    static JsonNode record() throws IOException {
        return JSON.readTree(Files.readString(DIR.resolve("reproduction.json")));
    }

    static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    static List<String> gitLsFiles() throws Exception {
        List<String> argv = new ArrayList<>(List.of("git", "ls-files", "--cached", "--others", "--exclude-standard",
                "-z", "--"));
        argv.addAll(CODE_INPUTS);
        Process process = new ProcessBuilder(argv).start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("git ls-files").isZero();
        return List.of(out.split("\0")).stream().filter(s -> !s.isEmpty()).toList();
    }

    @Test
    void theRecordIsAPassingNonDiagnosticRunOfACommit() throws Exception {
        JsonNode r = record();
        assertThat(r.get("experiment").asString()).isEqualTo("phase6-reproduction");
        assertThat(r.get("diagnostic").asBoolean()).isFalse();
        assertThat(r.get("pass").asBoolean()).isTrue();
        assertThat(r.get("commit").asString()).matches("[0-9a-f]{40}");
        JsonNode s = r.get("summary");
        for (String key : List.of("gates_pass", "performance_reproduced", "live_checks_pass", "cleanup_clean")) {
            assertThat(s.get(key).asBoolean()).as(key).isTrue();
        }
        // The runner is excluded from the code inputs (it may change while the evidence is produced), so the record
        // pins it: a changed verdict, comparison or masking rule needs a new reproduction.
        JsonNode runner = r.get("runner");
        assertThat(runner.get("file").asString()).isEqualTo("perf/reproduction.py");
        assertThat(sha256(Path.of(runner.get("file").asString()))).as("runner now vs recorded run")
                .isEqualTo(runner.get("sha256").asString());
    }

    @Test
    void theCurrentCodeIsTheReproducedCode() throws Exception {
        JsonNode inputs = record().get("code_inputs");
        Set<String> recorded = new TreeSet<>(inputs.propertyNames());
        assertThat(recorded).as("code inputs recorded").contains("build.gradle", "gradle.lockfile",
                "gradle/verification-metadata.xml", "perf/compose.yaml");
        // A commit that already carries the Phase 6 files is recorded without them, as the current tree is compared.
        assertThat(recorded).as("Phase 6 files are not code inputs").doesNotContainAnyElementsOf(PHASE6_FILES);
        Set<String> current = new TreeSet<>(gitLsFiles());
        current.removeAll(PHASE6_FILES);
        assertThat(current).as("code inputs now vs reproduced commit").isEqualTo(recorded);
        for (String path : recorded) {
            assertThat(sha256(Path.of(path))).as(path).isEqualTo(inputs.get(path).asString());
        }
    }

    @Test
    void theEnvironmentStartedEmpty() throws IOException {
        JsonNode r = record();
        JsonNode fresh = r.get("fresh_environment");
        assertThat(fresh.get("clone_head").asString()).isEqualTo(r.get("commit").asString());
        for (String key : List.of("clone_dir_outside_repo", "clone_status_clean", "build_dir_absent",
                "gradle_user_home_empty")) {
            assertThat(fresh.get(key).asBoolean()).as(key).isTrue();
        }
        for (String kind : List.of("containers", "volumes", "networks")) {
            assertThat(fresh.get("compose_resources_before").get(kind).isEmpty()).as("before " + kind).isTrue();
            assertThat(r.get("cleanup").get("resources_after").get(kind).isEmpty()).as("after " + kind).isTrue();
        }
        assertThat(r.get("cleanup").get("clone_removed").asBoolean()).isTrue();
        JsonNode env = r.get("environment");
        assertThat(env.get("gradle_user_home_downloaded_bytes").asLong()).as("dependencies downloaded again")
                .isGreaterThan(50_000_000L);
        assertThat(env.get("host").get("power").asString()).isEqualTo("AC");
    }

    @Test
    void everyRequiredGateOfTheCommitPassedWithItsJunitXml() throws Exception {
        JsonNode gates = record().get("gates");
        assertThat(new TreeSet<>(gates.propertyNames())).isEqualTo(new TreeSet<>(GATES));
        var factory = DocumentBuilderFactory.newInstance();
        for (String gate : GATES) {
            JsonNode g = gates.get(gate);
            assertThat(g.get("pass").asBoolean()).as(gate).isTrue();
            assertThat(g.get("exit").asInt()).as(gate).isZero();
            assertThat(g.get("junit_files").isEmpty()).as(gate + " junit").isFalse();
            int tests = 0;
            int bad = 0;
            for (Map.Entry<String, JsonNode> file : g.get("junit_files").properties()) {
                Path xml = DIR.resolve(g.get("junit_dir").asString()).resolve(file.getKey());
                assertThat(sha256(xml)).as(xml.toString()).isEqualTo(file.getValue().asString());
                Element suite = factory.newDocumentBuilder().parse(xml.toFile()).getDocumentElement();
                tests += Integer.parseInt(suite.getAttribute("tests"));
                for (String attr : List.of("failures", "errors", "skipped")) {
                    String value = suite.getAttribute(attr);
                    bad += value.isEmpty() ? 0 : Integer.parseInt(value);
                }
            }
            assertThat(tests).as(gate + " tests").isPositive().isEqualTo(g.get("tests").asInt());
            assertThat(bad).as(gate + " failures/errors/skips").isZero();
        }
    }

    @Test
    void theRepresentativeScenariosReachTheSameVerdictsAsPhase5() throws Exception {
        JsonNode perf = record().get("performance");
        Path dir = DIR.resolve(perf.get("dir").asString());
        for (Map.Entry<String, JsonNode> file : perf.get("files").properties()) {
            assertThat(sha256(dir.resolve(file.getKey()))).as(file.getKey()).isEqualTo(file.getValue().asString());
        }
        JsonNode results = JSON.readTree(Files.readString(dir.resolve("results.json")));
        JsonNode phase5 = JSON.readTree(Files.readString(Path.of("docs/experiments/phase5/results.json")));
        JsonNode cmp = perf.get("comparison");
        assertThat(cmp.get("reproduced").asBoolean()).isTrue();
        for (String scenario : List.of("normal", "recheck")) {
            JsonNode cell = results.get("cells").get(scenario);
            assertThat(cell.get("valid_runs").asInt()).as(scenario).isEqualTo(1);
            JsonNode run = JSON.readTree(Files.readString(dir.resolve("runs/" + scenario + "-r1.json")));
            assertThat(run.get("valid").asBoolean()).as(scenario).isTrue();
            assertThat(sha256(dir.resolve(run.get("summary_file").asString())))
                    .isEqualTo(run.get("summary_sha256").asString());
            assertThat(sha256(dir.resolve(run.get("prometheus").get("file").asString())))
                    .isEqualTo(run.get("prometheus").get("sha256").asString());
            assertThat(run.get("config").get("profile").asString()).isEqualTo("cg4");
            double p95 = cell.get("stages").get("measure").get("p95_ms").get(0).asDouble();
            JsonNode c = cmp.get("cells").get(scenario);
            assertThat(c.get("p95_ms").get("phase6").asDouble()).isEqualTo(p95);
            assertThat(c.get("p95_ms").get("phase5_median").asDouble()).isEqualTo(
                    phase5.get("cells").get(scenario).get("stages").get("measure").get("p95_ms_median_valid")
                            .asDouble());
        }
        JsonNode recovery = results.get("cells").get("recheck").get("recovery").get(0).get("recheck");
        assertThat(recovery.get("closed_after_clear_s").isNull()).as("CLOSED after the clear").isFalse();
        assertThat(recovery.get("open_after_refault_s").isNull()).as("OPEN after the re-fault").isFalse();
        JsonNode hypotheses = cmp.get("hypotheses");
        assertThat(new TreeSet<>(hypotheses.propertyNames())).containsExactlyInAnyOrder("normal_detail_p95_le_500ms",
                "normal_http_success_ge_99_9pct", "normal_valid_price_ge_99pct", "normal_dropped_zero");
        for (Map.Entry<String, JsonNode> h : hypotheses.properties()) {
            assertThat(h.getValue().get("phase6").asString()).as(h.getKey())
                    .isEqualTo(results.get("hypotheses").get(h.getKey()).get("verdict").asString())
                    .isEqualTo(phase5.get("hypotheses").get(h.getKey()).get("verdict").asString())
                    .isEqualTo("SUPPORTED");
        }
    }

    @Test
    void theApiContractAndTheFaultsReproduceOnTheComposeStack() throws IOException {
        JsonNode live = record().get("live");
        Map<String, JsonNode> checks = new LinkedHashMap<>();
        live.get("checks").forEach(c -> checks.put(c.get("name").asString(), c));
        assertThat(checks.keySet()).containsExactlyElementsOf(LIVE_CHECKS);
        checks.forEach((name, c) -> assertThat(c.get("pass").asBoolean()).as(name).isTrue());
        // Local failures never reach the supplier (PROJECT_PLAN 14.4, Phase 1 API contract).
        for (String name : List.of("detail_invalid_guests", "detail_invalid_dates", "detail_stay_not_found",
                "price_check_invalid_request", "fault_db_down_stay_data_unavailable")) {
            assertThat(checks.get(name).get("supplier").get("attempts").asDouble()).as(name).isZero();
        }
        JsonNode partial = checks.get("fault_supplier_503_detail_partial");
        assertThat(partial.get("offers_states").toString()).isEqualTo("[\"UNKNOWN\"]");
        assertThat(partial.get("circuit_offers_after").asString()).isEqualTo("OPEN");
        assertThat(partial.get("supplier").get("circuit_open_offers").asDouble()).isPositive();
        assertThat(partial.get("supplier").get("attempts_offers").asDouble())
                .isLessThan(partial.get("requests").asDouble());
        JsonNode unavailable = checks.get("fault_supplier_503_price_check_unavailable");
        assertThat(unavailable.get("statuses").toString()).isEqualTo("[503]");
        assertThat(unavailable.get("circuit_recheck_after").asString()).isEqualTo("OPEN");
        assertThat(checks.get("fault_supplier_latency_deadline").get("max_ms").asDouble()).isLessThanOrEqualTo(1150.0);
        assertThat(checks.get("fault_supplier_recovery_closed").get("seconds").asDouble())
                .isGreaterThanOrEqualTo(10.0).isLessThanOrEqualTo(45.0);
        assertThat(live.get("app_env").get("TRIPRUSH_PERF_PROFILE").asString()).isEqualTo("cg4");
        for (String service : List.of("app", "mysql", "wiremock", "prometheus", "grafana")) {
            assertThat(live.get("containers").get(service).get("image").asString()).as(service).contains("@sha256:");
        }
    }

    @Test
    void thePortfolioDocumentsLinkOnlyToExistingFiles() throws IOException {
        Pattern link = Pattern.compile("\\]\\(([^)#\\s]+)(#[^)]*)?\\)");
        for (String doc : DOCS) {
            Path path = Path.of(doc);
            assertThat(Files.exists(path)).as(doc).isTrue();
            Matcher m = link.matcher(Files.readString(path));
            while (m.find()) {
                String target = m.group(1);
                if (target.matches("[a-z]+:.*")) {
                    continue;
                }
                Path resolved = path.toAbsolutePath().getParent().resolve(target).normalize();
                assertThat(Files.exists(resolved)).as(doc + " -> " + target).isTrue();
            }
        }
    }
}
