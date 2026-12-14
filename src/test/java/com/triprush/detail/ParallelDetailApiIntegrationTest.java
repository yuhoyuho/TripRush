package com.triprush.detail;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.triprush.TripRushApplication;
import com.triprush.offer.internal.adapter.out.http.SupplierHttpClient;
import com.triprush.review.ReviewSummaryQuery;
import com.triprush.support.MySqlContainerSupport;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Comparison group 5 end to end (PROJECT_PLAN 8, 10 API/Concurrency): MockMvc + MySQL (Testcontainers) + WireMock
 * with parallel optional areas, circuit breaker and shared bulkhead on. The response contract is the sequential one
 * (5.3 examples). For a supplier slower than its stage, the response, the physical HTTP end and the return of the
 * HTTP connection, bulkhead permit, executor threads and DB connections are checked separately. The safe 3s
 * response limit is kept on purpose, so only the per-request budget limit can end the in-flight call early.
 */
@Tag("integration")
@Tag("critical")
@Tag("concurrency")
@SpringBootTest(classes = TripRushApplication.class)
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(ParallelDetailApiIntegrationTest.Config.class)
class ParallelDetailApiIntegrationTest {
    static final WireMockServer SUPPLIER = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    static final String QUERY = "?checkIn=2026-12-20&checkOut=2026-12-22&guests=2";
    static final String STAY_42 = "{\"id\":42,\"name\":\"TripRush Hotel\",\"description\":\"도심 숙소\",\"timeZone\":\"Asia/Seoul\"}";
    static final String AVAILABLE_OFFERS = "{\"status\":\"AVAILABLE\",\"items\":[{\"roomId\":\"room-1\",\"rateId\":\"rate-1\","
            + "\"price\":{\"amount\":\"240000\",\"currency\":\"KRW\",\"basis\":\"TOTAL_INCL_TAX_FEES\"}}]}";
    static final String REVIEWS_12 = "{\"status\":\"AVAILABLE\",\"count\":12,\"averageRating\":4.50}";
    static final String UNKNOWN = "{\"status\":\"UNKNOWN\",\"items\":[]}";
    static final String REVIEWS_UNAVAILABLE = "{\"status\":\"UNAVAILABLE\",\"count\":null,\"averageRating\":null}";

    static {
        SUPPLIER.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
        registry.add("triprush.supplier.base-url", SUPPLIER::baseUrl);
        registry.add("triprush.supplier.mapping-location", () -> "classpath:supplier/api-test-mappings.csv");
        registry.add("triprush.detail.execution", () -> "parallel");
        registry.add("triprush.supplier.circuit-breaker.enabled", () -> "true");
        registry.add("triprush.supplier.bulkhead.enabled", () -> "true");
        // Target budgets (RESILIENCE_POLICY 예산): overall 1s, stay 200, review 150, supplier 550, reserve 100.
        registry.add("triprush.deadline.detail.overall", () -> "1000ms");
        registry.add("triprush.deadline.supplier", () -> "550ms");
    }

    @AfterAll
    static void stop() {
        SUPPLIER.stop();
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(Instant.parse("2026-12-08T09:00:00Z"), ZoneOffset.UTC);
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MeterRegistry meters;
    @Autowired
    SupplierHttpClient http;
    @Autowired
    DataSource dataSource;
    @MockitoSpyBean
    ReviewSummaryQuery reviews;
    @Autowired
    org.springframework.context.ApplicationContext context;

    static byte[] fixture(String name) throws IOException {
        try (InputStream in = ParallelDetailApiIntegrationTest.class.getResourceAsStream("/supplier/" + name)) {
            return in.readAllBytes();
        }
    }

    @BeforeEach
    void reset() throws Exception {
        SUPPLIER.resetAll();
        jdbc.sql("delete from stay_review_summaries").update();
        jdbc.sql("delete from stays").update();
        com.triprush.catalog.internal.CatalogTestSupport.invalidateDetailCache(context);
        jdbc.sql("insert into stays (id, name, description, sale_status, time_zone, created_at, updated_at) "
                + "values (42, 'TripRush Hotel', '도심 숙소', 'ACTIVE', 'Asia/Seoul', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))")
                .update();
        jdbc.sql("insert into stay_review_summaries values (42, 12, 4.50, UTC_TIMESTAMP(6))").update();
    }

    void serveOffers(int status, byte[] body, int delayMillis) {
        SUPPLIER.stubFor(get(urlPathEqualTo("/supplier/v1/stays/supplier-stay-42/offers")).willReturn(aResponse()
                .withStatus(status).withHeader("Content-Type", "application/json").withBody(body)
                .withFixedDelay(delayMillis)));
    }

    void expectDetail(String json) throws Exception {
        mvc.perform(MockMvcRequestBuilders.get("/stays/42/detail" + QUERY)).andExpect(status().isOk())
                .andExpect(content().json(json, JsonCompareMode.STRICT));
    }

    double counter(String name, String... tags) {
        var counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    double gauge(String name, String... tags) {
        return meters.get(name).tags(tags).gauge().value();
    }

    long submittedLookups() {
        return meters.find("triprush.detail.lookup.queue.wait").timers().stream().mapToLong(Timer::count).sum();
    }

    int supplierRequests() {
        return SUPPLIER.findAll(anyRequestedFor(anyUrl())).size();
    }

    int activeDbConnections() {
        try {
            return dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void normalDetailKeepsTheSequentialContract() throws Exception {
        serveOffers(200, fixture("valid/offers-available.json"), 0);
        double before = counter("triprush.detail.lookups", "area", "supplier", "result", "adopted");
        expectDetail("{\"stay\":" + STAY_42 + ",\"offers\":" + AVAILABLE_OFFERS + ",\"reviews\":" + REVIEWS_12
                + ",\"partial\":false}");
        assertThat(counter("triprush.detail.lookups", "area", "supplier", "result", "adopted")).isEqualTo(before + 1);
        assertThat(supplierRequests()).isEqualTo(1);
    }

    @Test
    void reviewAndSupplierFailIndependentlyAndTogether() throws Exception {
        serveOffers(503, "{\"code\":\"SUPPLIER_ERROR\"}".getBytes(), 0);
        expectDetail("{\"stay\":" + STAY_42 + ",\"offers\":" + UNKNOWN + ",\"reviews\":" + REVIEWS_12 + ",\"partial\":true}");
        doThrow(new DataAccessResourceFailureException("connection refused at 10.0.0.1")).when(reviews).find(42L);
        expectDetail("{\"stay\":" + STAY_42 + ",\"offers\":" + UNKNOWN + ",\"reviews\":" + REVIEWS_UNAVAILABLE
                + ",\"partial\":true}");
        serveOffers(200, fixture("valid/offers-available.json"), 0);
        expectDetail("{\"stay\":" + STAY_42 + ",\"offers\":" + AVAILABLE_OFFERS + ",\"reviews\":" + REVIEWS_UNAVAILABLE
                + ",\"partial\":true}");
    }

    @Test
    void missingStayStartsNoOptionalWork() throws Exception {
        long submitted = submittedLookups();
        mvc.perform(MockMvcRequestBuilders.get("/stays/999/detail" + QUERY)).andExpect(status().isNotFound());
        assertThat(submittedLookups()).isEqualTo(submitted);
        assertThat(supplierRequests()).isZero();
    }

    /**
     * Supplier answers after 2s; the stage is 550ms. The response is UNKNOWN at about the stage end. The in-flight
     * exchange is cut by the per-request budget limit (not the 3s configured limit), counted as deadline_cut and, having
     * lasted past the slow-call threshold, as one slow circuit sample; every resource is back shortly after the response.
     */
    @Test
    void slowSupplierIsCutAtTheStageEndAndAllResourcesReturn() throws Exception {
        serveOffers(200, fixture("valid/offers-available.json"), 2_000);
        double cutBefore = counter("triprush.supplier.http.attempts", "operation", "offers", "result", "deadline_cut");
        double bufferedBefore = gauge("triprush.supplier.circuit.buffered", "operation", "offers");
        long start = System.nanoTime();
        String body = mvc.perform(MockMvcRequestBuilders.get("/stays/42/detail" + QUERY)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long responded = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(body).contains("\"offers\":" + UNKNOWN).contains("\"reviews\":" + REVIEWS_12).contains("\"partial\":true");
        assertThat(responded).isBetween(500L, 900L);

        long drainStart = System.nanoTime();
        awaitTrue(() -> http.poolStats().getLeased() == 0
                && gauge("triprush.supplier.bulkhead.available") == gauge("triprush.supplier.bulkhead.max")
                && gauge("executor.active", "name", "detail.supplier") == 0
                && gauge("executor.active", "name", "detail.review") == 0
                && activeDbConnections() == 0);
        // The physical call ended with the stage, not with the 2s supplier answer or the 3s client limit.
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - drainStart)).isLessThan(300L);
        assertThat(counter("triprush.supplier.http.attempts", "operation", "offers", "result", "deadline_cut"))
                .isEqualTo(cutBefore + 1);
        // Cut at about 550ms, past the 400ms slow-call threshold: one slow sample, never a failure.
        assertThat(gauge("triprush.supplier.circuit.buffered", "operation", "offers")).isEqualTo(bufferedBefore + 1);
        assertThat(supplierRequests()).isEqualTo(1);
    }

    static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("resources returned within 3s").isLessThan(end);
            Thread.sleep(5);
        }
    }
}
