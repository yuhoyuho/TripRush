package com.triprush.offer.internal.adapter.out.http;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.triprush.offer.Money;
import com.triprush.offer.OfferItem;
import com.triprush.offer.Selection;
import com.triprush.offer.StayConditions;
import com.triprush.offer.internal.application.FailureKind;
import com.triprush.offer.internal.application.OffersReply;
import com.triprush.offer.internal.application.RecheckReply;
import com.triprush.offer.internal.application.SupplierQuery;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** PROJECT_PLAN 10절 HTTP Adapter Test(Phase 1 범위): 계약 전체 거부, 상태 분류, 재시도·리다이렉트 없음, 제한과 본문 상한. */
@Tag("integration")
class HttpSupplierOfferAdapterTest {
    static final String OFFERS_PATH = "/supplier/v1/stays/supplier-stay-42/offers";
    static final String RECHECK_PATH = "/supplier/v1/stays/supplier-stay-42/price-check";
    static final SupplierQuery QUERY = new SupplierQuery("supplier-stay-42",
            new StayConditions(LocalDate.parse("2026-12-20"), LocalDate.parse("2026-12-22"), 2));
    static final Selection SELECTION = new Selection("room-1", "rate-1");
    static final LongSupplier PLENTY = () -> TimeUnit.SECONDS.toNanos(4);
    /** Short response limit keeps the timeout case fast; lease/connect follow the safe profile. */
    static final SupplierHttpProfile PROFILE = new SupplierHttpProfile(100, 200, 300, 4, 4);

    static WireMockServer wiremock;
    SimpleMeterRegistry registry;
    SupplierHttpClient http;
    HttpSupplierOfferAdapter adapter;

    @BeforeAll
    static void start() {
        wiremock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        wiremock.start();
    }

    @AfterAll
    static void stop() {
        wiremock.stop();
    }

    @BeforeEach
    void setUp() {
        wiremock.resetAll();
        registry = new SimpleMeterRegistry();
        http = SupplierHttpClient.create(PROFILE, registry);
        adapter = new HttpSupplierOfferAdapter(http, URI.create(wiremock.baseUrl()), registry);
    }

    @AfterEach
    void tearDown() throws IOException {
        http.close();
    }

    static byte[] fixture(String name) throws IOException {
        try (InputStream in = HttpSupplierOfferAdapterTest.class.getResourceAsStream("/supplier/" + name)) {
            return in.readAllBytes();
        }
    }

    static ResponseDefinitionBuilder json(int status, byte[] body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }

    void serveOffers(ResponseDefinitionBuilder response) {
        wiremock.stubFor(get(urlPathEqualTo(OFFERS_PATH)).withQueryParam("checkIn", equalTo("2026-12-20"))
                .withQueryParam("checkOut", equalTo("2026-12-22")).withQueryParam("guests", equalTo("2"))
                .willReturn(response));
    }

    void serveRecheck(ResponseDefinitionBuilder response) {
        wiremock.stubFor(post(urlPathEqualTo(RECHECK_PATH)).willReturn(response));
    }

    double attempts(String operation, String result) {
        var counter = registry.find("triprush.supplier.http.attempts").tag("operation", operation).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void availableOffersKeepOnlySellableRates() throws IOException {
        serveOffers(json(200, fixture("valid/offers-available.json")));
        assertThat(adapter.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Rooms(
                List.of(new OfferItem("room-1", "rate-1", Money.parse("240000", "KRW", Money.BASIS)))));
        assertThat(attempts("offers", "success")).isEqualTo(1);
    }

    @Test
    void noInventoryIsAValidSoldOut() throws IOException {
        serveOffers(json(200, fixture("valid/offers-no-inventory.json")));
        assertThat(adapter.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.NoInventory());
    }

    @ParameterizedTest
    @ValueSource(strings = {"offers-amount-number.json", "offers-available-without-sellable.json",
            "offers-duplicate-key.json", "offers-duplicate-room.json", "offers-guests-mismatch.json",
            "offers-mixed-bad-price.json", "recheck-malformed.json"})
    void anyOffersViolationRejectsTheWholeResponse(String name) throws IOException {
        serveOffers(json(200, fixture("invalid/" + name)));
        assertThat(adapter.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CONTRACT_VIOLATION));
        assertThat(attempts("offers", "contract_violation")).isEqualTo(1);
    }

    @Test
    void recheckSendsSelectionWithoutDisplayedPrice() throws IOException {
        serveRecheck(json(200, fixture("valid/recheck-available.json")));
        assertThat(adapter.recheck(QUERY, SELECTION, PLENTY))
                .isEqualTo(new RecheckReply.Available(Money.parse("240000.00", "KRW", Money.BASIS)));
        wiremock.verify(1, postRequestedFor(urlPathEqualTo(RECHECK_PATH)).withRequestBody(equalToJson(
                "{\"roomId\":\"room-1\",\"rateId\":\"rate-1\",\"checkIn\":\"2026-12-20\",\"checkOut\":\"2026-12-22\",\"guests\":2}")));
    }

    @Test
    void recheckSoldOutReasons() throws IOException {
        serveRecheck(json(200, fixture("valid/recheck-no-inventory.json")));
        assertThat(adapter.recheck(QUERY, SELECTION, PLENTY)).isEqualTo(new RecheckReply.NoInventory());
        wiremock.resetAll();
        serveRecheck(json(200, fixture("valid/recheck-rate-removed.json")));
        assertThat(adapter.recheck(QUERY, SELECTION, PLENTY)).isEqualTo(new RecheckReply.RateRemoved());
    }

    @ParameterizedTest
    @ValueSource(strings = {"recheck-malformed.json", "recheck-missing-price.json", "recheck-rate-mismatch.json",
            "recheck-removed-with-price.json", "recheck-unsupported-currency.json"})
    void anyRecheckViolationIsAFailure(String name) throws IOException {
        serveRecheck(json(200, fixture("invalid/" + name)));
        assertThat(adapter.recheck(QUERY, SELECTION, PLENTY)).isEqualTo(new RecheckReply.Failed(FailureKind.CONTRACT_VIOLATION));
    }

    @Test
    void contractConformingInvalidSelectionIsAnInputRejection() {
        serveRecheck(json(400, ("{\"code\":\"INVALID_SELECTION\",\"supplierStayId\":\"supplier-stay-42\",\"roomId\":\"room-1\","
                + "\"rateId\":\"rate-1\",\"checkIn\":\"2026-12-20\",\"checkOut\":\"2026-12-22\",\"guests\":2}").getBytes()));
        assertThat(adapter.recheck(QUERY, SELECTION, PLENTY)).isEqualTo(new RecheckReply.InvalidSelection());
        assertThat(attempts("recheck", "invalid_selection")).isEqualTo(1);
    }

    @Test
    void invalidSelectionWithMismatchedEchoIsASupplierFailure() {
        serveRecheck(json(400, ("{\"code\":\"INVALID_SELECTION\",\"supplierStayId\":\"supplier-stay-42\",\"roomId\":\"room-9\","
                + "\"rateId\":\"rate-1\",\"checkIn\":\"2026-12-20\",\"checkOut\":\"2026-12-22\",\"guests\":2}").getBytes()));
        assertThat(adapter.recheck(QUERY, SELECTION, PLENTY)).isEqualTo(new RecheckReply.Failed(FailureKind.CONTRACT_VIOLATION));
    }

    @ParameterizedTest
    @ValueSource(ints = {503, 500, 429, 404, 401, 403, 400, 204})
    void otherStatusesFailOnceWithoutRetry(int status) {
        serveOffers(json(status, "{\"code\":\"SUPPLIER_ERROR\"}".getBytes()));
        assertThat(adapter.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.HTTP_STATUS));
        wiremock.verify(1, getRequestedFor(urlPathEqualTo(OFFERS_PATH)));
        assertThat(attempts("offers", "http_status")).isEqualTo(1);
    }

    @Test
    void redirectIsNotFollowed() {
        serveOffers(aResponse().withStatus(302).withHeader("Location", wiremock.baseUrl() + "/elsewhere"));
        assertThat(adapter.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.HTTP_STATUS));
        wiremock.verify(0, getRequestedFor(urlPathEqualTo("/elsewhere")));
    }

    @Test
    void headerDelayBeyondResponseLimitTimesOut() throws IOException {
        serveOffers(json(200, fixture("valid/offers-available.json")).withFixedDelay(800));
        long start = System.nanoTime();
        assertThat(adapter.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.TIMEOUT));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(250L, 700L);
    }

    @Test
    void oversizedBodyIsCancelledAndTheConnectionDiscarded() {
        byte[] big = new byte[600 * 1024];
        java.util.Arrays.fill(big, (byte) ' ');
        serveOffers(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(big)
                .withChunkedDribbleDelay(60, 1500));
        long start = System.nanoTime();
        assertThat(adapter.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CONTRACT_VIOLATION));
        // Draining the rest would take the full 1.5s dribble; cancel() stops early and leases nothing.
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(1400L);
        assertThat(http.poolStats().getLeased()).isZero();
    }

    @Test
    void exhaustedBudgetBeforeIoMakesNoRequest() {
        serveOffers(json(200, new byte[0]));
        assertThat(adapter.offers(QUERY, () -> 0)).isEqualTo(new OffersReply.Failed(FailureKind.BUDGET_EXHAUSTED));
        wiremock.verify(0, getRequestedFor(urlPathEqualTo(OFFERS_PATH)));
        assertThat(attempts("offers", "budget_exhausted")).isZero();
    }

    @Test
    void budgetBelowOneMillisecondMakesNoRequest() {
        // A 0ms client timeout would mean "infinite"; a sub-millisecond budget therefore starts nothing.
        serveOffers(json(200, new byte[0]));
        assertThat(adapter.offers(QUERY, () -> TimeUnit.MICROSECONDS.toNanos(500)))
                .isEqualTo(new OffersReply.Failed(FailureKind.BUDGET_EXHAUSTED));
        wiremock.verify(0, getRequestedFor(urlPathEqualTo(OFFERS_PATH)));
    }

    @Test
    void remainingBudgetBoundsAnInFlightExchangeBelowTheConfiguredLimit() throws IOException {
        // Configured response limit 300ms; the stage has 120ms left. The exchange ends near 120ms, is counted as a
        // deadline cut (not a supplier timeout) and the connection goes back to the pool.
        serveOffers(json(200, fixture("valid/offers-available.json")).withFixedDelay(800));
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(120);
        long start = System.nanoTime();
        assertThat(adapter.offers(QUERY, () -> Math.max(0, end - System.nanoTime())))
                .isEqualTo(new OffersReply.Failed(FailureKind.DEADLINE_CUT));
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isBetween(100L, 250L);
        assertThat(attempts("offers", "deadline_cut")).isEqualTo(1);
        assertThat(attempts("offers", "timeout")).isZero();
        wiremock.verify(1, getRequestedFor(urlPathEqualTo(OFFERS_PATH)));
        assertThat(http.poolStats().getLeased()).isZero();
    }

    /** Rebuilds the client and adapter with other limits (the setUp pair is closed first). */
    void useProfile(SupplierHttpProfile profile) throws IOException {
        http.close();
        http = SupplierHttpClient.create(profile, registry);
        adapter = new HttpSupplierOfferAdapter(http, URI.create(wiremock.baseUrl()), registry);
    }

    @Test
    void configuredLeaseTimeoutStaysAPoolTimeoutWhenOnlyTheResponseLimitWasShortened() throws Exception {
        // Lease 100ms, response 300ms, one connection. With 200ms left only the response limit is shortened; the
        // second call waits for the held connection and the configured 100ms lease fires: a pool fault, not a cut.
        useProfile(new SupplierHttpProfile(100, 200, 300, 1, 1));
        serveOffers(json(200, fixture("valid/offers-available.json")).withFixedDelay(250));
        CompletableFuture<OffersReply> holder = CompletableFuture.supplyAsync(() -> adapter.offers(QUERY, PLENTY));
        long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (http.poolStats().getLeased() == 0 && System.nanoTime() < waitUntil) {
            Thread.onSpinWait();
        }
        assertThat(http.poolStats().getLeased()).isEqualTo(1);
        assertThat(adapter.offers(QUERY, () -> TimeUnit.MILLISECONDS.toNanos(200)))
                .isEqualTo(new OffersReply.Failed(FailureKind.POOL_TIMEOUT));
        assertThat(attempts("offers", "pool_timeout")).isEqualTo(1);
        assertThat(attempts("offers", "deadline_cut")).isZero();
        holder.get(2, TimeUnit.SECONDS);
    }

    @Test
    void configuredResponseTimeoutStaysATimeoutWhenOnlyTheLeaseLimitWasShortened() throws IOException {
        // Lease 500ms, response 100ms. With 300ms left only the lease limit is shortened; the supplier is silent
        // past the configured 100ms response limit: a supplier timeout, not a cut.
        useProfile(new SupplierHttpProfile(500, 200, 100, 4, 4));
        serveOffers(json(200, fixture("valid/offers-available.json")).withFixedDelay(800));
        assertThat(adapter.offers(QUERY, () -> TimeUnit.MILLISECONDS.toNanos(300)))
                .isEqualTo(new OffersReply.Failed(FailureKind.TIMEOUT));
        assertThat(attempts("offers", "timeout")).isEqualTo(1);
        assertThat(attempts("offers", "deadline_cut")).isZero();
    }

    @Test
    void budgetAboveTheConfiguredLimitKeepsTheSupplierTimeout() throws IOException {
        serveOffers(json(200, fixture("valid/offers-available.json")).withFixedDelay(800));
        assertThat(adapter.offers(QUERY, () -> TimeUnit.MILLISECONDS.toNanos(2_000)))
                .isEqualTo(new OffersReply.Failed(FailureKind.TIMEOUT));
        assertThat(attempts("offers", "timeout")).isEqualTo(1);
        assertThat(attempts("offers", "deadline_cut")).isZero();
    }

    @Test
    void budgetExhaustedDuringTheCallDropsTheResult() throws IOException {
        // Body chunks arrive every ~40ms (each read within the 80ms inactivity limit) but the whole body takes ~200ms,
        // so the valid answer is complete only after the stage end: LATE_RESULT, not a timeout.
        serveOffers(json(200, fixture("valid/offers-available.json")).withChunkedDribbleDelay(5, 200));
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(80);
        AtomicLong reads = new AtomicLong();
        LongSupplier remaining = () -> {
            reads.incrementAndGet();
            return Math.max(0, end - System.nanoTime());
        };
        assertThat(adapter.offers(QUERY, remaining)).isEqualTo(new OffersReply.Failed(FailureKind.LATE_RESULT));
        assertThat(attempts("offers", "budget_exhausted")).isEqualTo(1);
        assertThat(reads.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void refusedConnectionIsAConnectFailure() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        var refused = new HttpSupplierOfferAdapter(http, URI.create("http://127.0.0.1:" + closedPort), registry);
        assertThat(refused.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CONNECT));
        assertThat(attempts("offers", "connect")).isEqualTo(1);
    }
}
