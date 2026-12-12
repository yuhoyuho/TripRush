package com.triprush.spike.phase0;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.triprush.spike.support.MySqlContainerSupport;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/** §14.2 instrumentation: Actuator-Prometheus scrape, available binders and a cross-checked custom counter. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.tomcat.mbeanregistry.enabled=true")
class InstrumentationTest {
    @DynamicPropertySource
    static void mysql(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
    }

    @Autowired
    Environment environment;
    @Autowired
    MeterRegistry registry;

    RestClient app() {
        return RestClient.create("http://localhost:" + environment.getProperty("local.server.port"));
    }

    Set<String> families(String scrape) {
        Set<String> names = new TreeSet<>();
        Matcher m = Pattern.compile("(?m)^# TYPE (\\S+) ").matcher(scrape);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    @Test
    void prometheusScrapeExposesRuntimePoolAndHttpServerMetrics() {
        assertThat(app().get().uri("/actuator/health").retrieve().body(String.class)).contains("UP");
        String scrape = app().get().uri("/actuator/prometheus").retrieve().body(String.class);
        Set<String> names = families(scrape);
        System.out.println("metric_families=" + names.size());
        System.out.println("families=" + String.join(",", names));
        // jvm_gc_pause_seconds appears only after the first GC, so it is not a startup invariant.
        assertThat(names).contains("jvm_memory_used_bytes", "jvm_gc_memory_allocated_bytes_total", "process_cpu_usage",
                "hikaricp_connections_active", "hikaricp_connections_pending", "http_server_requests_seconds",
                "tomcat_threads_busy_threads", "executor_active_threads");
        // Not provided automatically: HttpClient 5 pool and Caffeine stats need explicit binding (Phase 0 finding).
        assertThat(names).noneMatch(n -> n.startsWith("httpcomponents_httpclient_pool"));
        assertThat(names).noneMatch(n -> n.startsWith("cache_"));
    }

    int arrivalsFor(RestClient supplier, Counter attempts, WireMockServer wiremock) {
        wiremock.resetRequests();
        for (int i = 0; i < 3; i++) {
            attempts.increment();
            try {
                supplier.get().uri("/supplier/v1/stays/s-1/offers").retrieve().toBodilessEntity();
            } catch (org.springframework.web.client.HttpServerErrorException expected) {
                // a failed physical attempt
            }
        }
        return wiremock.getAllServeEvents().size();
    }

    @Test
    void customPhysicalCallCounterMatchesWireMockArrivalsOnlyWithoutRetries() throws Exception {
        WireMockServer wiremock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wiremock.start();
        try {
            wiremock.stubFor(get("/supplier/v1/stays/s-1/offers").willReturn(aResponse().withStatus(503)));
            // RestClient.create() picks HttpClient 5 with its default retry strategy, which repeats 503/429 once.
            Counter hidden = Counter.builder("triprush.supplier.http.attempts")
                    .tag("operation", "offers-default-client").tag("result", "server_error").register(registry);
            int defaultArrivals = arrivalsFor(RestClient.create(wiremock.baseUrl()), hidden, wiremock);
            System.out.println("default_client_logical=3 arrivals=" + defaultArrivals);
            assertThat(defaultArrivals).isEqualTo(6);

            Counter attempts = Counter.builder("triprush.supplier.http.attempts")
                    .tag("operation", "offers").tag("result", "server_error").register(registry);
            try (var client = org.apache.hc.client5.http.impl.classic.HttpClients.custom()
                    .disableAutomaticRetries().disableRedirectHandling().build()) {
                RestClient supplier = RestClient.builder().baseUrl(wiremock.baseUrl())
                        .requestFactory(new org.springframework.http.client.HttpComponentsClientHttpRequestFactory(client))
                        .build();
                int arrivals = arrivalsFor(supplier, attempts, wiremock);
                System.out.println("no_retry_client_logical=3 arrivals=" + arrivals);
                assertThat(arrivals).isEqualTo(3);
            }
            String scrape = app().get().uri("/actuator/prometheus").retrieve().body(String.class);
            assertThat(scrape).contains(
                    "triprush_supplier_http_attempts_total{operation=\"offers\",result=\"server_error\"} 3.0");
        } finally {
            wiremock.stop();
        }
    }
}
