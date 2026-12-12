package com.triprush.offer.internal.adapter.out.resilience;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.triprush.offer.Selection;
import com.triprush.offer.StayConditions;
import com.triprush.offer.internal.adapter.out.http.HttpSupplierOfferAdapter;
import com.triprush.offer.internal.adapter.out.http.SupplierHttpClient;
import com.triprush.offer.internal.adapter.out.http.SupplierHttpProfile;
import com.triprush.offer.internal.adapter.out.resilience.ResilientSupplierOfferPortTest.MutableClock;
import com.triprush.offer.internal.application.FailureKind;
import com.triprush.offer.internal.application.OffersReply;
import com.triprush.offer.internal.application.RecheckReply;
import com.triprush.offer.internal.application.SupplierQuery;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * PROJECT_PLAN 10절 HTTP Adapter Test의 Phase 2 범위: 실제 HttpClient와 WireMock에서 5xx·429·Timeout·미확인 4xx 실패
 * 표본, OPEN 동안 제휴사 물리 요청 0건, HALF_OPEN 시험 후 정상 복구와 재장애, 계약상 선택 오류의 표본 제외, Bulkhead 거부의
 * 미호출과 HTTP 풀·허용권 복귀. 서킷 시계만 가짜이고 HTTP 시간은 실제다.
 */
@Tag("integration")
class ResilientSupplierHttpTest {
    static final String OFFERS_PATH = "/supplier/v1/stays/supplier-stay-42/offers";
    static final String RECHECK_PATH = "/supplier/v1/stays/supplier-stay-42/price-check";
    static final SupplierQuery QUERY = new SupplierQuery("supplier-stay-42",
            new StayConditions(LocalDate.parse("2026-12-20"), LocalDate.parse("2026-12-22"), 2));
    static final Selection SELECTION = new Selection("room-1", "rate-1");
    static final LongSupplier PLENTY = () -> TimeUnit.SECONDS.toNanos(4);
    /** Short response limit keeps timeout cases fast; lease/connect follow the safe profile. */
    static final SupplierHttpProfile PROFILE = new SupplierHttpProfile(100, 200, 300, 8, 8);
    static final Duration PAST_OPEN_WAIT = Duration.ofSeconds(10).plusMillis(1);

    static WireMockServer wiremock;
    SimpleMeterRegistry registry;
    SupplierHttpClient http;
    MutableClock clock;
    ResilientSupplierOfferPort guard;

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
        clock = new MutableClock(Instant.parse("2026-12-13T00:00:00Z"));
        guard = guard(SupplierResilienceProfile.planDefaults(4));
    }

    ResilientSupplierOfferPort guard(SupplierResilienceProfile profile) {
        return (ResilientSupplierOfferPort) ResilientSupplierOfferPort.wrap(
                new HttpSupplierOfferAdapter(http, URI.create(wiremock.baseUrl()), registry), profile, clock, registry);
    }

    @AfterEach
    void tearDown() throws IOException {
        http.close();
    }

    static byte[] fixture(String name) throws IOException {
        try (InputStream in = ResilientSupplierHttpTest.class.getResourceAsStream("/supplier/" + name)) {
            return in.readAllBytes();
        }
    }

    static ResponseDefinitionBuilder json(int status, byte[] body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }

    void serveOffers(ResponseDefinitionBuilder response) {
        wiremock.stubFor(get(urlPathEqualTo(OFFERS_PATH)).willReturn(response));
    }

    void serveRecheck(ResponseDefinitionBuilder response) {
        wiremock.stubFor(post(urlPathEqualTo(RECHECK_PATH)).willReturn(response));
    }

    int physicalRequests() {
        return wiremock.countRequestsMatching(anyRequestedFor(anyUrl()).build()).getCount();
    }

    CircuitBreaker offers() {
        return guard.breaker(ResilientSupplierOfferPort.OFFERS);
    }

    void callOffers(int times) {
        for (int i = 0; i < times; i++) {
            guard.offers(QUERY, PLENTY);
        }
    }

    @Test
    void serverErrorsAndThrottlingOpenTheCircuitAndOpenSendsNothing() throws IOException {
        serveOffers(aResponse().withStatus(503));
        callOffers(5);
        serveOffers(aResponse().withStatus(429));
        callOffers(4);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        callOffers(1);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(physicalRequests()).isEqualTo(10);

        serveOffers(json(200, fixture("valid/offers-available.json")));
        for (int i = 0; i < 5; i++) {
            assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CIRCUIT_OPEN));
        }
        assertThat(physicalRequests()).isEqualTo(10);
        assertThat(http.poolStats().getLeased()).isZero();
        assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(4);
    }

    @Test
    void halfOpenTrialsRecoverThenARelapseReopens() throws IOException {
        serveOffers(aResponse().withStatus(500));
        callOffers(10);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);

        serveOffers(json(200, fixture("valid/offers-available.json")));
        clock.advance(PAST_OPEN_WAIT);
        for (int i = 0; i < 3; i++) {
            assertThat(guard.offers(QUERY, PLENTY)).isInstanceOf(OffersReply.Rooms.class);
        }
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(physicalRequests()).isEqualTo(13);

        serveOffers(aResponse().withStatus(500));
        callOffers(10);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        clock.advance(PAST_OPEN_WAIT);
        callOffers(3);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(physicalRequests()).isEqualTo(26);
        assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CIRCUIT_OPEN));
        assertThat(physicalRequests()).isEqualTo(26);
    }

    @Test
    void responseTimeoutsAreFailureSamples() {
        serveOffers(aResponse().withStatus(200).withFixedDelay(500));
        callOffers(10);
        assertThat(offers().getMetrics().getNumberOfFailedCalls()).isEqualTo(10);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void contractualInvalidSelectionIsExcludedButUnconfirmed4xxIsAFailure() {
        serveRecheck(json(400, ("{\"code\":\"INVALID_SELECTION\",\"supplierStayId\":\"supplier-stay-42\","
                + "\"roomId\":\"room-1\",\"rateId\":\"rate-1\",\"checkIn\":\"2026-12-20\",\"checkOut\":\"2026-12-22\","
                + "\"guests\":2}").getBytes()));
        for (int i = 0; i < 10; i++) {
            assertThat(guard.recheck(QUERY, SELECTION, PLENTY)).isEqualTo(new RecheckReply.InvalidSelection());
        }
        CircuitBreaker recheck = guard.breaker(ResilientSupplierOfferPort.RECHECK);
        assertThat(recheck.getMetrics().getNumberOfBufferedCalls()).isZero();

        serveRecheck(aResponse().withStatus(404));
        for (int i = 0; i < 10; i++) {
            assertThat(guard.recheck(QUERY, SELECTION, PLENTY)).isEqualTo(new RecheckReply.Failed(FailureKind.HTTP_STATUS));
        }
        assertThat(recheck.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void bulkheadRejectionsSendNothingAndPermitsAndConnectionsReturn() throws Exception {
        guard = guard(SupplierResilienceProfile.planDefaults(2));
        serveOffers(json(200, fixture("valid/offers-no-inventory.json")).withFixedDelay(200));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(6);
        List<Future<OffersReply>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 6; i++) {
                calls.add(pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return guard.offers(QUERY, PLENTY);
                }));
            }
            start.countDown();
            int answered = 0;
            int rejected = 0;
            for (Future<OffersReply> call : calls) {
                OffersReply reply = call.get(5, TimeUnit.SECONDS);
                if (reply instanceof OffersReply.NoInventory) {
                    answered++;
                } else if (reply.equals(new OffersReply.Failed(FailureKind.BULKHEAD_FULL))) {
                    rejected++;
                }
            }
            assertThat(answered).isEqualTo(2);
            assertThat(rejected).isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
        assertThat(physicalRequests()).isEqualTo(2);
        assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(2);
        assertThat(http.poolStats().getLeased()).isZero();
        assertThat(offers().getMetrics().getNumberOfBufferedCalls()).isEqualTo(2);
    }
}
