package com.triprush.offer.internal.adapter.out.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.triprush.offer.Money;
import com.triprush.offer.Selection;
import com.triprush.offer.StayConditions;
import com.triprush.offer.internal.application.FailureKind;
import com.triprush.offer.internal.application.OffersReply;
import com.triprush.offer.internal.application.RecheckReply;
import com.triprush.offer.internal.application.SupplierOfferPort;
import com.triprush.offer.internal.application.SupplierQuery;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/**
 * PROJECT_PLAN 10절 Concurrency/HTTP Adapter의 서킷·Bulkhead 불변식(ADR-0004): 거부 시 미호출과 허용권 반환, OPEN 10초
 * 실값과 HALF_OPEN 시험·복구·재장애, 무시 결과의 표본 제외, 늦은 정상 응답의 성공(느린 호출) 기록, 작업별 서킷 분리.
 * 시계와 나노 시계는 가짜이고 동시성은 시작 게이트와 최대 대기로 통제한다.
 */
class ResilientSupplierOfferPortTest {
    static final SupplierQuery QUERY = new SupplierQuery("supplier-stay-42",
            new StayConditions(LocalDate.parse("2026-12-20"), LocalDate.parse("2026-12-22"), 2));
    static final Selection SELECTION = new Selection("room-1", "rate-1");
    static final LongSupplier PLENTY = () -> TimeUnit.SECONDS.toNanos(4);
    static final OffersReply OK = new OffersReply.NoInventory();
    static final OffersReply FAIL = new OffersReply.Failed(FailureKind.HTTP_STATUS);
    static final Duration PAST_OPEN_WAIT = Duration.ofSeconds(10).plusMillis(1);

    MutableClock clock;
    AtomicLong nanos;
    FakePort port;
    SimpleMeterRegistry registry;
    ResilientSupplierOfferPort guard;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-13T00:00:00Z"));
        nanos = new AtomicLong();
        port = new FakePort();
        registry = new SimpleMeterRegistry();
        guard = build(SupplierResilienceProfile.planDefaults(4));
    }

    ResilientSupplierOfferPort build(SupplierResilienceProfile profile) {
        Bulkhead bulkhead = Bulkhead.of("supplier", BulkheadConfig.custom()
                .maxConcurrentCalls(profile.bulkheadMaxConcurrentCalls()).maxWaitDuration(Duration.ZERO).build());
        CircuitBreakerConfig config = ResilientSupplierOfferPort.breakerConfig(profile, clock);
        ResilientSupplierOfferPort built = new ResilientSupplierOfferPort(port, bulkhead, CircuitBreaker.of("o", config),
                CircuitBreaker.of("r", config), nanos::get, registry);
        built.bindMetrics();
        return built;
    }

    CircuitBreaker offers() {
        return guard.breaker(ResilientSupplierOfferPort.OFFERS);
    }

    void failOffers(int times) {
        port.offers = () -> FAIL;
        for (int i = 0; i < times; i++) {
            guard.offers(QUERY, PLENTY);
        }
    }

    double rejections(String operation, String reason) {
        var counter = registry.find("triprush.supplier.resilience.rejections").tag("operation", operation)
                .tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void appliesPlanInitialValues() {
        CircuitBreakerConfig config = offers().getCircuitBreakerConfig();
        assertThat(config.getSlidingWindowType()).isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED);
        assertThat(config.getSlidingWindowSize()).isEqualTo(20);
        assertThat(config.getMinimumNumberOfCalls()).isEqualTo(10);
        assertThat(config.getFailureRateThreshold()).isEqualTo(50f);
        assertThat(config.getSlowCallDurationThreshold()).isEqualTo(Duration.ofMillis(400));
        assertThat(config.getSlowCallRateThreshold()).isEqualTo(50f);
        assertThat(config.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
        assertThat(config.isAutomaticTransitionFromOpenToHalfOpenEnabled()).isFalse();
        assertThat(guard.bulkhead().getBulkheadConfig().getMaxWaitDuration()).isEqualTo(Duration.ZERO);
    }

    @Test
    void opensAtMinimumCallsAndBlocksPhysicalCallsWhileReturningTheBulkheadPermit() {
        failOffers(9);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        failOffers(1);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(port.offerCalls.get()).isEqualTo(10);

        port.offers = () -> OK;
        for (int i = 0; i < 5; i++) {
            assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CIRCUIT_OPEN));
        }
        assertThat(port.offerCalls.get()).isEqualTo(10);
        assertThat(rejections("offers", "circuit_open")).isEqualTo(5);
        assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(4);
        assertThat(offers().getMetrics().getNumberOfNotPermittedCalls()).isEqualTo(5);
    }

    @Test
    void openWaitsTenSecondsThenHalfOpenTrialsCloseTheCircuit() {
        failOffers(10);
        port.offers = () -> OK;

        // Resilience4j 2.4.0 OpenState: trial allowed only when clock.instant() is strictly after open + 10s.
        clock.advance(Duration.ofSeconds(10));
        assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CIRCUIT_OPEN));
        assertThat(port.offerCalls.get()).isEqualTo(10);

        clock.advance(Duration.ofMillis(1));
        for (int trial = 1; trial <= 3; trial++) {
            assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(OK);
            assertThat(offers().getState())
                    .isEqualTo(trial < 3 ? CircuitBreaker.State.HALF_OPEN : CircuitBreaker.State.CLOSED);
        }
        assertThat(port.offerCalls.get()).isEqualTo(13);
        assertThat(registry.find("triprush.supplier.circuit.transitions").tag("from", "HALF_OPEN").tag("to", "CLOSED")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void halfOpenFailureReopensForAnotherFullWait() {
        failOffers(10);
        clock.advance(PAST_OPEN_WAIT);
        failOffers(3);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(port.offerCalls.get()).isEqualTo(13);

        port.offers = () -> OK;
        clock.advance(Duration.ofSeconds(10));
        assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CIRCUIT_OPEN));
        clock.advance(Duration.ofMillis(1));
        assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(OK);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
    }

    @Test
    void halfOpenAllowsExactlyThreeConcurrentTrials() throws Exception {
        failOffers(10);
        clock.advance(PAST_OPEN_WAIT);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(3);
        port.offers = () -> {
            entered.countDown();
            await(release);
            return OK;
        };
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Future<OffersReply>> trials = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                trials.add(pool.submit(() -> guard.offers(QUERY, PLENTY)));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            // Bulkhead (4) still has one permit, so this attempt reaches the breaker and is refused as a 4th trial.
            assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.CIRCUIT_OPEN));
            release.countDown();
            for (Future<OffersReply> trial : trials) {
                assertThat(trial.get(5, TimeUnit.SECONDS)).isEqualTo(OK);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(port.offerCalls.get()).isEqualTo(13);
        assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(4);
    }

    @Test
    void halfOpenBulkheadRejectionsKeepTrialPermitsAndSamples() throws Exception {
        guard = build(SupplierResilienceProfile.planDefaults(1));
        failOffers(10);
        clock.advance(PAST_OPEN_WAIT);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        port.offers = () -> {
            entered.countDown();
            await(release);
            return OK;
        };
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<OffersReply> first = pool.submit(() -> guard.offers(QUERY, PLENTY));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            int buffered = offers().getMetrics().getNumberOfBufferedCalls();
            for (int i = 0; i < 5; i++) {
                assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.BULKHEAD_FULL));
            }
            assertThat(offers().getMetrics().getNumberOfBufferedCalls()).isEqualTo(buffered);
            assertThat(offers().getMetrics().getNumberOfNotPermittedCalls()).isZero();
            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(OK);
        } finally {
            pool.shutdownNow();
        }
        port.offers = () -> OK;
        guard.offers(QUERY, PLENTY);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        guard.offers(QUERY, PLENTY);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(port.offerCalls.get()).isEqualTo(13);
        assertThat(rejections("offers", "bulkhead_full")).isEqualTo(5);
    }

    @Test
    void halfOpenIgnoredOutcomesReturnTrialPermits() {
        failOffers(10);
        clock.advance(PAST_OPEN_WAIT);
        port.offers = () -> new OffersReply.Failed(FailureKind.BUDGET_EXHAUSTED);
        for (int i = 0; i < 5; i++) {
            guard.offers(QUERY, PLENTY);
        }
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        port.offers = () -> OK;
        for (int i = 0; i < 3; i++) {
            assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(OK);
        }
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void ignoredOutcomesAreNotSamples() {
        port.offers = () -> new OffersReply.Failed(FailureKind.BUDGET_EXHAUSTED);
        port.recheck = RecheckReply.InvalidSelection::new;
        for (int i = 0; i < 10; i++) {
            guard.offers(QUERY, PLENTY);
            guard.recheck(QUERY, SELECTION, PLENTY);
        }
        assertThat(offers().getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(guard.breaker(ResilientSupplierOfferPort.RECHECK).getMetrics().getNumberOfBufferedCalls()).isZero();

        failOffers(9);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        failOffers(1);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void classifiesSupplierOutcomes() {
        port.recheck = () -> new RecheckReply.Available(Money.parse("240000", "KRW", Money.BASIS));
        guard.recheck(QUERY, SELECTION, PLENTY);
        port.recheck = RecheckReply.NoInventory::new;
        guard.recheck(QUERY, SELECTION, PLENTY);
        port.recheck = RecheckReply.RateRemoved::new;
        guard.recheck(QUERY, SELECTION, PLENTY);
        for (FailureKind kind : List.of(FailureKind.POOL_TIMEOUT, FailureKind.CONNECT, FailureKind.TIMEOUT,
                FailureKind.IO, FailureKind.HTTP_STATUS, FailureKind.CONTRACT_VIOLATION)) {
            port.recheck = () -> new RecheckReply.Failed(kind);
            guard.recheck(QUERY, SELECTION, PLENTY);
        }
        var metrics = guard.breaker(ResilientSupplierOfferPort.RECHECK).getMetrics();
        assertThat(metrics.getNumberOfSuccessfulCalls()).isEqualTo(3);
        assertThat(metrics.getNumberOfFailedCalls()).isEqualTo(6);
    }

    /**
     * A sent exchange cut by the deadline (DEADLINE_CUT) is excluded while it lasted at most the slow-call threshold
     * (400ms; Resilience4j counts slow only when strictly above it); past it, it is a slow sample, so a slow supplier
     * behind cut budgets still opens the circuit.
     */
    @Test
    void deadlineCutPastTheSlowThresholdIsASlowSampleSoTheCircuitStillOpens() {
        replyAfter(120, FailureKind.DEADLINE_CUT);
        guard.offers(QUERY, PLENTY);
        replyAfter(400, FailureKind.DEADLINE_CUT);
        guard.offers(QUERY, PLENTY);
        assertThat(offers().getMetrics().getNumberOfBufferedCalls()).isZero();

        replyAfter(401, FailureKind.DEADLINE_CUT);
        for (int i = 0; i < 10; i++) {
            assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.DEADLINE_CUT));
        }
        var metrics = offers().getMetrics();
        assertThat(metrics.getNumberOfFailedCalls()).isZero();
        assertThat(metrics.getNumberOfSlowSuccessfulCalls()).isEqualTo(10);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    /** Nothing was sent (BUDGET_EXHAUSTED): never a sample, however long the caller was delayed after the permit. */
    @Test
    void unsentBudgetExhaustionIsNeverASampleEvenAfterALongDelay() {
        replyAfter(900, FailureKind.BUDGET_EXHAUSTED);
        for (int i = 0; i < 10; i++) {
            guard.offers(QUERY, PLENTY);
        }
        assertThat(offers().getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    void replyAfter(long millis, FailureKind kind) {
        port.offers = () -> {
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
            return new OffersReply.Failed(kind);
        };
    }

    @Test
    void lateValidAnswerIsASlowSuccessNotAFailure() {
        port.offers = () -> {
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(450));
            return new OffersReply.Failed(FailureKind.LATE_RESULT);
        };
        assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(new OffersReply.Failed(FailureKind.LATE_RESULT));
        var metrics = offers().getMetrics();
        assertThat(metrics.getNumberOfFailedCalls()).isZero();
        assertThat(metrics.getNumberOfSlowSuccessfulCalls()).isEqualTo(1);
    }

    @Test
    void slowSuccessesAloneOpenTheCircuit() {
        port.offers = () -> {
            nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(401));
            return OK;
        };
        for (int i = 0; i < 10; i++) {
            assertThat(guard.offers(QUERY, PLENTY)).isEqualTo(OK);
        }
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void operationsHaveSeparateCircuits() {
        failOffers(10);
        assertThat(offers().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        port.recheck = RecheckReply.NoInventory::new;
        assertThat(guard.recheck(QUERY, SELECTION, PLENTY)).isEqualTo(new RecheckReply.NoInventory());
        assertThat(port.recheckCalls.get()).isEqualTo(1);
    }

    @Test
    void unexpectedAdapterFaultIsRecordedOnceAndReleasesThePermit() {
        port.offers = () -> {
            throw new IllegalStateException("boom");
        };
        assertThatThrownBy(() -> guard.offers(QUERY, PLENTY)).isInstanceOf(IllegalStateException.class);
        assertThat(offers().getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(4);
    }

    @RepeatedTest(5)
    void concurrentOverloadRejectsWithoutCallingAndReturnsEveryPermit() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        port.offers = () -> {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            await(release);
            inFlight.decrementAndGet();
            return OK;
        };
        ExecutorService pool = Executors.newFixedThreadPool(20);
        List<Future<OffersReply>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                calls.add(pool.submit(() -> {
                    await(start);
                    return guard.offers(QUERY, PLENTY);
                }));
            }
            start.countDown();
            // Every thread has either entered the supplier (holding a permit) or been rejected, before the release.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (port.offerCalls.get() + rejections("offers", "bulkhead_full") < 20 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            release.countDown();
            int ok = 0;
            int full = 0;
            for (Future<OffersReply> call : calls) {
                OffersReply reply = call.get(5, TimeUnit.SECONDS);
                if (reply.equals(OK)) {
                    ok++;
                } else if (reply.equals(new OffersReply.Failed(FailureKind.BULKHEAD_FULL))) {
                    full++;
                }
            }
            assertThat(ok).isEqualTo(4);
            assertThat(full).isEqualTo(16);
        } finally {
            pool.shutdownNow();
        }
        assertThat(maxInFlight.get()).isEqualTo(4);
        assertThat(port.offerCalls.get()).isEqualTo(4);
        assertThat(guard.bulkhead().getMetrics().getAvailableConcurrentCalls()).isEqualTo(4);
        assertThat(offers().getMetrics().getNumberOfBufferedCalls()).isEqualTo(4);
    }

    @Test
    void bothGuardsOffReturnsTheAdapterUnchanged() {
        var off = new SupplierResilienceProfile(false, 20, 10, 50f, Duration.ofMillis(400), 50f, Duration.ofSeconds(10),
                3, false, 12);
        SimpleMeterRegistry fresh = new SimpleMeterRegistry();
        assertThat(ResilientSupplierOfferPort.wrap(port, off, clock, fresh)).isSameAs(port);
        assertThat(fresh.getMeters()).isEmpty();
        assertThat(ResilientSupplierOfferPort.wrap(port, SupplierResilienceProfile.planDefaults(12), clock, fresh))
                .isInstanceOf(ResilientSupplierOfferPort.class);
        assertThat(fresh.find("triprush.supplier.circuit.state").tag("operation", "offers").gauge().value()).isZero();
        assertThat(fresh.find("triprush.supplier.bulkhead.available").gauge().value()).isEqualTo(12);
    }

    static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("gate timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static final class FakePort implements SupplierOfferPort {
        final AtomicInteger offerCalls = new AtomicInteger();
        final AtomicInteger recheckCalls = new AtomicInteger();
        volatile Supplier<OffersReply> offers = () -> OK;
        volatile Supplier<RecheckReply> recheck = RecheckReply.NoInventory::new;

        @Override
        public OffersReply offers(SupplierQuery query, LongSupplier remainingNanos) {
            offerCalls.incrementAndGet();
            return offers.get();
        }

        @Override
        public RecheckReply recheck(SupplierQuery query, Selection selection, LongSupplier remainingNanos) {
            recheckCalls.incrementAndGet();
            return recheck.get();
        }
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            now = new AtomicReference<>(start);
        }

        void advance(Duration duration) {
            now.updateAndGet(i -> i.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}
