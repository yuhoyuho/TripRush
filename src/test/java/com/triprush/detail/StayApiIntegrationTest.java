package com.triprush.detail;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.triprush.TripRushApplication;
import com.triprush.catalog.StayCatalog;
import com.triprush.offer.Selection;
import com.triprush.offer.internal.application.OffersReply;
import com.triprush.offer.internal.application.RecheckReply;
import com.triprush.offer.internal.application.SupplierOfferPort;
import com.triprush.offer.internal.application.SupplierQuery;
import com.triprush.review.ReviewSummaryQuery;
import com.triprush.support.MySqlContainerSupport;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * PROJECT_PLAN 10절 API Integration Test: MockMvc + MySQL(Testcontainers) + WireMock. Expected bodies are the 5.3
 * examples. Covers cache bypass, zero supplier calls on local failure, transaction end before HTTP and hidden internals.
 */
@Tag("integration")
@Tag("critical")
@SpringBootTest(classes = TripRushApplication.class)
@AutoConfigureMockMvc
@org.springframework.context.annotation.Import(StayApiIntegrationTest.Config.class)
class StayApiIntegrationTest {
    static final WireMockServer SUPPLIER = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    static final String QUERY = "?checkIn=2026-12-20&checkOut=2026-12-22&guests=2";
    static final String STAY_42 = "{\"id\":42,\"name\":\"TripRush Hotel\",\"description\":\"도심 숙소\",\"timeZone\":\"Asia/Seoul\"}";
    static final String AVAILABLE_OFFERS = "{\"status\":\"AVAILABLE\",\"items\":[{\"roomId\":\"room-1\",\"rateId\":\"rate-1\","
            + "\"price\":{\"amount\":\"240000\",\"currency\":\"KRW\",\"basis\":\"TOTAL_INCL_TAX_FEES\"}}]}";
    static final String REVIEWS_12 = "{\"status\":\"AVAILABLE\",\"count\":12,\"averageRating\":4.50}";
    static final String PRICE_CHECK_BODY = "{\"roomId\":\"room-1\",\"rateId\":\"rate-1\",\"checkIn\":\"2026-12-20\","
            + "\"checkOut\":\"2026-12-22\",\"guests\":2,\"displayedPrice\":{\"amount\":\"240000\",\"currency\":\"KRW\","
            + "\"basis\":\"TOTAL_INCL_TAX_FEES\"}}";

    static {
        SUPPLIER.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        MySqlContainerSupport.register(registry);
        registry.add("triprush.supplier.base-url", SUPPLIER::baseUrl);
        registry.add("triprush.supplier.mapping-location", () -> "classpath:supplier/api-test-mappings.csv");
    }

    @AfterAll
    static void stop() {
        SUPPLIER.stop();
    }

    /** Fixed wall clock (5.3 examples use 2026-12-08T09:00:00Z) and a probe recording state at the supplier call. */
    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(Instant.parse("2026-12-08T09:00:00Z"), ZoneOffset.UTC);
        }

        @Bean
        SupplierCallProbe supplierCallProbe() {
            return new SupplierCallProbe();
        }

        @Bean
        static BeanPostProcessor supplierPortProbe(org.springframework.beans.factory.ObjectProvider<SupplierCallProbe> probe,
                org.springframework.beans.factory.ObjectProvider<DataSource> dataSource) {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof SupplierOfferPort port)) {
                        return bean;
                    }
                    return new SupplierOfferPort() {
                        @Override
                        public OffersReply offers(SupplierQuery query, LongSupplier remaining) {
                            probe.getObject().record(dataSource.getObject());
                            return port.offers(query, remaining);
                        }

                        @Override
                        public RecheckReply recheck(SupplierQuery query, Selection selection, LongSupplier remaining) {
                            probe.getObject().record(dataSource.getObject());
                            return port.recheck(query, selection, remaining);
                        }
                    };
                }
            };
        }
    }

    static final class SupplierCallProbe {
        final List<String> observations = new ArrayList<>();

        void record(DataSource dataSource) {
            try {
                int active = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections();
                observations.add("tx=" + TransactionSynchronizationManager.isActualTransactionActive() + ",active=" + active);
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    SupplierCallProbe probe;
    @MockitoSpyBean
    StayCatalog catalog;
    @MockitoSpyBean
    ReviewSummaryQuery reviews;
    @Autowired
    org.springframework.context.ApplicationContext context;

    static byte[] fixture(String name) throws IOException {
        try (InputStream in = StayApiIntegrationTest.class.getResourceAsStream("/supplier/" + name)) {
            return in.readAllBytes();
        }
    }

    @BeforeEach
    void reset() throws Exception {
        SUPPLIER.resetAll();
        probe.observations.clear();
        jdbc.sql("delete from stay_review_summaries").update();
        jdbc.sql("delete from stays").update();
        com.triprush.catalog.internal.CatalogTestSupport.invalidateDetailCache(context);
        insertStay(42, "ACTIVE");
        insertStay(43, "INACTIVE");
        insertStay(44, "ACTIVE");
        insertStay(45, "ACTIVE");
        jdbc.sql("insert into stay_review_summaries values (42, 12, 4.50, UTC_TIMESTAMP(6))").update();
        jdbc.sql("insert into stay_review_summaries values (44, 0, null, UTC_TIMESTAMP(6))").update();
    }

    void insertStay(long id, String status) {
        jdbc.sql("insert into stays (id, name, description, sale_status, time_zone, created_at, updated_at) "
                + "values (?, 'TripRush Hotel', '도심 숙소', ?, 'Asia/Seoul', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))")
                .params(id, status).update();
    }

    void serveOffers(String supplierStayId, int status, byte[] body) {
        SUPPLIER.stubFor(get(urlPathEqualTo("/supplier/v1/stays/" + supplierStayId + "/offers"))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    void serveRecheck(int status, String body) {
        SUPPLIER.stubFor(post(urlPathEqualTo("/supplier/v1/stays/supplier-stay-42/price-check"))
                .willReturn(aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body)));
    }

    static String recheckBody(String status, String priceJson) {
        return "{\"status\":\"" + status + "\",\"supplierStayId\":\"supplier-stay-42\",\"roomId\":\"room-1\",\"rateId\":\"rate-1\","
                + "\"checkIn\":\"2026-12-20\",\"checkOut\":\"2026-12-22\",\"guests\":2,"
                + (priceJson == null ? "\"available\":false}" : "\"available\":true,\"price\":" + priceJson + "}");
    }

    ResultActions detail(String path) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.get(path));
    }

    ResultActions priceCheck(long stayId, String body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.post("/stays/" + stayId + "/price-check").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    int supplierRequests() {
        return SUPPLIER.findAll(anyRequestedFor(anyUrl())).size();
    }

    // ---- GET /stays/{stayId}/detail ----

    @Test
    void normalDetail() throws Exception {
        serveOffers("supplier-stay-42", 200, fixture("valid/offers-available.json"));
        detail("/stays/42/detail" + QUERY).andExpect(status().isOk()).andExpect(content().json(
                "{\"stay\":" + STAY_42 + ",\"offers\":" + AVAILABLE_OFFERS + ",\"reviews\":" + REVIEWS_12 + ",\"partial\":false}",
                JsonCompareMode.STRICT));
        assertThat(probe.observations).containsExactly("tx=false,active=0");
    }

    @Test
    void soldOutWithoutReviews() throws Exception {
        serveOffers("supplier-stay-44", 200, new String(fixture("valid/offers-no-inventory.json"))
                .replace("supplier-stay-42", "supplier-stay-44").getBytes());
        detail("/stays/44/detail" + QUERY).andExpect(status().isOk()).andExpect(content().json(
                "{\"stay\":" + STAY_42.replace("42", "44") + ",\"offers\":{\"status\":\"SOLD_OUT\",\"items\":[]},"
                        + "\"reviews\":{\"status\":\"EMPTY\",\"count\":0,\"averageRating\":null},\"partial\":false}",
                JsonCompareMode.STRICT));
    }

    @Test
    void supplierFailureIsPartialWithoutPrices() throws Exception {
        serveOffers("supplier-stay-42", 503, "{\"code\":\"SUPPLIER_ERROR\"}".getBytes());
        detail("/stays/42/detail" + QUERY).andExpect(status().isOk()).andExpect(content().json(
                "{\"stay\":" + STAY_42 + ",\"offers\":{\"status\":\"UNKNOWN\",\"items\":[]},\"reviews\":" + REVIEWS_12
                        + ",\"partial\":true}", JsonCompareMode.STRICT));
        assertThat(supplierRequests()).isEqualTo(1);
    }

    @Test
    void contractViolationIsUnknown() throws Exception {
        serveOffers("supplier-stay-42", 200, fixture("invalid/offers-mixed-bad-price.json"));
        detail("/stays/42/detail" + QUERY).andExpect(status().isOk())
                .andExpect(content().json("{\"offers\":{\"status\":\"UNKNOWN\",\"items\":[]},\"partial\":true}"));
    }

    @Test
    void reviewFailureIsPartial() throws Exception {
        serveOffers("supplier-stay-42", 200, fixture("valid/offers-available.json"));
        doThrow(new DataAccessResourceFailureException("connection refused at 10.0.0.1")).when(reviews).find(42L);
        detail("/stays/42/detail" + QUERY).andExpect(status().isOk()).andExpect(content().json(
                "{\"stay\":" + STAY_42 + ",\"offers\":" + AVAILABLE_OFFERS
                        + ",\"reviews\":{\"status\":\"UNAVAILABLE\",\"count\":null,\"averageRating\":null},\"partial\":true}",
                JsonCompareMode.STRICT));
    }

    @Test
    void supplierAndReviewFailTogether() throws Exception {
        serveOffers("supplier-stay-42", 429, new byte[0]);
        doThrow(new DataAccessResourceFailureException("down")).when(reviews).find(42L);
        detail("/stays/42/detail" + QUERY).andExpect(status().isOk()).andExpect(content().json(
                "{\"stay\":" + STAY_42 + ",\"offers\":{\"status\":\"UNKNOWN\",\"items\":[]},"
                        + "\"reviews\":{\"status\":\"UNAVAILABLE\",\"count\":null,\"averageRating\":null},\"partial\":true}",
                JsonCompareMode.STRICT));
    }

    @Test
    void missingMappingIsUnknownWithoutSupplierCall() throws Exception {
        detail("/stays/45/detail" + QUERY).andExpect(status().isOk())
                .andExpect(content().json("{\"offers\":{\"status\":\"UNKNOWN\",\"items\":[]},\"partial\":true}"));
        assertThat(supplierRequests()).isZero();
    }

    @Test
    void inactiveOrMissingStayIsNotFoundWithoutSupplierCall() throws Exception {
        detail("/stays/43/detail" + QUERY).andExpect(status().isNotFound())
                .andExpect(content().json("{\"code\":\"STAY_NOT_FOUND\"}", JsonCompareMode.STRICT));
        detail("/stays/999/detail" + QUERY).andExpect(status().isNotFound())
                .andExpect(content().json("{\"code\":\"STAY_NOT_FOUND\"}", JsonCompareMode.STRICT));
        assertThat(supplierRequests()).isZero();
    }

    @Test
    void stayLookupFailureIsUnavailableWithoutSupplierCallOrInternals() throws Exception {
        doThrow(new DataAccessResourceFailureException("jdbc:mysql://secret-host:3306 refused")).when(catalog).findForDetail(42L);
        detail("/stays/42/detail" + QUERY).andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"code\":\"STAY_DATA_UNAVAILABLE\"}", JsonCompareMode.STRICT));
        assertThat(supplierRequests()).isZero();
    }

    @Test
    void invalidDetailRequests() throws Exception {
        detail("/stays/42/detail?checkIn=2026-12-20&checkOut=2026-12-19&guests=2").andExpect(status().isBadRequest())
                .andExpect(content().json("{\"code\":\"INVALID_REQUEST\",\"violations\":[{\"field\":\"checkOut\","
                        + "\"code\":\"MUST_BE_AFTER_CHECK_IN\"}]}", JsonCompareMode.STRICT));
        detail("/stays/42/detail?checkIn=2026-12-20&checkOut=2027-01-20&guests=9").andExpect(status().isBadRequest())
                .andExpect(content().json("{\"code\":\"INVALID_REQUEST\",\"violations\":[{\"field\":\"checkOut\","
                        + "\"code\":\"STAY_TOO_LONG\"},{\"field\":\"guests\",\"code\":\"OUT_OF_RANGE\"}]}", JsonCompareMode.STRICT));
        detail("/stays/42/detail?checkIn=2026-02-30&guests=x").andExpect(status().isBadRequest())
                .andExpect(content().json("{\"code\":\"INVALID_REQUEST\",\"violations\":[{\"field\":\"checkIn\","
                        + "\"code\":\"INVALID_FORMAT\"},{\"field\":\"checkOut\",\"code\":\"REQUIRED\"},"
                        + "{\"field\":\"guests\",\"code\":\"INVALID_FORMAT\"}]}", JsonCompareMode.STRICT));
        for (String id : List.of("0", "-1", "9223372036854775808")) {
            detail("/stays/" + id + "/detail" + QUERY).andExpect(status().isBadRequest())
                    .andExpect(content().json("{\"code\":\"INVALID_REQUEST\",\"violations\":[{\"field\":\"stayId\","
                            + "\"code\":\"OUT_OF_RANGE\"}]}", JsonCompareMode.STRICT));
        }
        detail("/stays/abc/detail" + QUERY).andExpect(status().isBadRequest()).andExpect(content().json(
                "{\"violations\":[{\"field\":\"stayId\",\"code\":\"INVALID_FORMAT\"}]}"));
        // Past check-in is judged in the stay's local calendar after the stay is confirmed.
        detail("/stays/42/detail?checkIn=2026-12-07&checkOut=2026-12-09&guests=2").andExpect(status().isBadRequest())
                .andExpect(content().json("{\"code\":\"INVALID_REQUEST\",\"violations\":[{\"field\":\"checkIn\","
                        + "\"code\":\"CHECK_IN_IN_PAST\"}]}", JsonCompareMode.STRICT));
        detail("/stays/43/detail?checkIn=2026-12-07&checkOut=2026-12-09&guests=2").andExpect(status().isNotFound());
        assertThat(supplierRequests()).isZero();
    }

    // ---- POST /stays/{stayId}/price-check ----

    @Test
    void confirmed() throws Exception {
        serveRecheck(200, recheckBody("AVAILABLE", "{\"amount\":\"240000\",\"currency\":\"KRW\",\"basis\":\"TOTAL_INCL_TAX_FEES\"}"));
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isOk()).andExpect(content().json(
                "{\"status\":\"CONFIRMED\",\"checkedAt\":\"2026-12-08T09:00:00Z\",\"currentPrice\":{\"amount\":\"240000\","
                        + "\"currency\":\"KRW\",\"basis\":\"TOTAL_INCL_TAX_FEES\"}}", JsonCompareMode.STRICT));
        assertThat(probe.observations).containsExactly("tx=false,active=0");
    }

    @Test
    void sameAmountWithDifferentScaleIsConfirmed() throws Exception {
        serveRecheck(200, new String(fixture("valid/recheck-available.json")));
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isOk())
                .andExpect(content().json("{\"status\":\"CONFIRMED\",\"currentPrice\":{\"amount\":\"240000.00\"}}"));
    }

    @Test
    void priceChanged() throws Exception {
        serveRecheck(200, recheckBody("AVAILABLE", "{\"amount\":\"255000\",\"currency\":\"KRW\",\"basis\":\"TOTAL_INCL_TAX_FEES\"}"));
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isOk()).andExpect(content().json(
                "{\"status\":\"PRICE_CHANGED\",\"direction\":\"INCREASED\",\"checkedAt\":\"2026-12-08T09:00:00Z\","
                        + "\"currentPrice\":{\"amount\":\"255000\",\"currency\":\"KRW\",\"basis\":\"TOTAL_INCL_TAX_FEES\"}}",
                JsonCompareMode.STRICT));
    }

    @Test
    void rateRemovedIsSoldOutWithoutPrice() throws Exception {
        serveRecheck(200, recheckBody("RATE_REMOVED", null));
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isOk()).andExpect(content().json(
                "{\"status\":\"SOLD_OUT\",\"reason\":\"RATE_REMOVED\",\"checkedAt\":\"2026-12-08T09:00:00Z\"}",
                JsonCompareMode.STRICT));
    }

    @Test
    void supplierFailureAndCurrencyMismatchAreUnavailable() throws Exception {
        serveRecheck(503, "{\"code\":\"SUPPLIER_ERROR\",\"detail\":\"stack trace here\"}");
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isServiceUnavailable()).andExpect(content().json(
                "{\"status\":\"UNAVAILABLE\",\"code\":\"PRICE_CHECK_UNAVAILABLE\"}", JsonCompareMode.STRICT));
        SUPPLIER.resetAll();
        serveRecheck(200, recheckBody("AVAILABLE", "{\"amount\":\"240000.00\",\"currency\":\"USD\",\"basis\":\"TOTAL_INCL_TAX_FEES\"}"));
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isServiceUnavailable()).andExpect(content().json(
                "{\"status\":\"UNAVAILABLE\",\"code\":\"PRICE_CHECK_UNAVAILABLE\"}", JsonCompareMode.STRICT));
    }

    @Test
    void explicitInvalidSelection() throws Exception {
        serveRecheck(400, "{\"code\":\"INVALID_SELECTION\",\"supplierStayId\":\"supplier-stay-42\",\"roomId\":\"room-1\","
                + "\"rateId\":\"rate-1\",\"checkIn\":\"2026-12-20\",\"checkOut\":\"2026-12-22\",\"guests\":2}");
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isBadRequest())
                .andExpect(content().json("{\"code\":\"INVALID_SELECTION\"}", JsonCompareMode.STRICT));
    }

    @Test
    void recheckBypassesTheDetailCacheAndSkipsTheSupplierForAnInactiveStay() throws Exception {
        serveOffers("supplier-stay-42", 200, fixture("valid/offers-available.json"));
        detail("/stays/42/detail" + QUERY).andExpect(status().isOk());
        jdbc.sql("update stays set sale_status = 'INACTIVE' where id = 42").update();
        // The detail cache still serves ACTIVE ...
        detail("/stays/42/detail" + QUERY).andExpect(status().isOk());
        // ... but the re-check reads the database and makes no supplier call.
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isNotFound())
                .andExpect(content().json("{\"code\":\"STAY_NOT_FOUND\"}", JsonCompareMode.STRICT));
        SUPPLIER.verify(0, postRequestedFor(urlPathMatching(".*/price-check")));
    }

    @Test
    void localFailuresMakeNoSupplierCall() throws Exception {
        priceCheck(43, PRICE_CHECK_BODY).andExpect(status().isNotFound());
        priceCheck(999, PRICE_CHECK_BODY).andExpect(status().isNotFound());
        doThrow(new DataAccessResourceFailureException("pool exhausted")).when(catalog).currentSaleState(42L);
        priceCheck(42, PRICE_CHECK_BODY).andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"code\":\"STAY_DATA_UNAVAILABLE\"}", JsonCompareMode.STRICT));
        priceCheck(45, PRICE_CHECK_BODY).andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"status\":\"UNAVAILABLE\",\"code\":\"PRICE_CHECK_UNAVAILABLE\"}", JsonCompareMode.STRICT));
        priceCheck(44, PRICE_CHECK_BODY.replace("2026-12-20", "2026-12-07").replace("2026-12-22", "2026-12-09"))
                .andExpect(status().isBadRequest()).andExpect(content().json(
                        "{\"code\":\"INVALID_REQUEST\",\"violations\":[{\"field\":\"checkIn\",\"code\":\"CHECK_IN_IN_PAST\"}]}",
                        JsonCompareMode.STRICT));
        assertThat(supplierRequests()).isZero();
    }

    @Test
    void invalidPriceCheckRequests() throws Exception {
        priceCheck(42, PRICE_CHECK_BODY.replace("\"240000\"", "\"-1\"").replace("\"KRW\"", "\"EUR\""))
                .andExpect(status().isBadRequest()).andExpect(content().json("{\"code\":\"INVALID_REQUEST\",\"violations\":["
                        + "{\"field\":\"displayedPrice.amount\",\"code\":\"INVALID_AMOUNT\"},"
                        + "{\"field\":\"displayedPrice.currency\",\"code\":\"UNSUPPORTED_CURRENCY\"}]}", JsonCompareMode.STRICT));
        priceCheck(42, PRICE_CHECK_BODY.replace("TOTAL_INCL_TAX_FEES", "PER_NIGHT")).andExpect(status().isBadRequest())
                .andExpect(content().json("{\"violations\":[{\"field\":\"displayedPrice.basis\",\"code\":\"UNSUPPORTED_BASIS\"}]}"));
        priceCheck(42, PRICE_CHECK_BODY.replace("\"240000\"", "240000")).andExpect(status().isBadRequest())
                .andExpect(content().json("{\"violations\":[{\"field\":\"displayedPrice.amount\",\"code\":\"INVALID_AMOUNT\"}]}"));
        priceCheck(42, PRICE_CHECK_BODY.replace("\"guests\":2", "\"guests\":\"2\"").replace("room-1", "room 1"))
                .andExpect(status().isBadRequest()).andExpect(content().json("{\"code\":\"INVALID_REQUEST\",\"violations\":["
                        + "{\"field\":\"roomId\",\"code\":\"INVALID_FORMAT\"},{\"field\":\"guests\",\"code\":\"INVALID_FORMAT\"}]}",
                        JsonCompareMode.STRICT));
        priceCheck(42, "{\"roomId\":\"room-1\"").andExpect(status().isBadRequest())
                .andExpect(content().json("{\"code\":\"INVALID_REQUEST\"}"));
        priceCheck(42, "{}").andExpect(status().isBadRequest()).andExpect(content().json("{\"code\":\"INVALID_REQUEST\","
                + "\"violations\":[{\"field\":\"roomId\",\"code\":\"REQUIRED\"},{\"field\":\"rateId\",\"code\":\"REQUIRED\"},"
                + "{\"field\":\"checkIn\",\"code\":\"REQUIRED\"},{\"field\":\"checkOut\",\"code\":\"REQUIRED\"},"
                + "{\"field\":\"guests\",\"code\":\"REQUIRED\"},{\"field\":\"displayedPrice\",\"code\":\"REQUIRED\"}]}",
                JsonCompareMode.STRICT));
        assertThat(supplierRequests()).isZero();
    }
}
