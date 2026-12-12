package com.triprush.spike.phase0;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * §14.2 resilience-combination on Resilience4j 2.4.0 core: PROJECT_PLAN 6.3 order
 * "pre-check -> Semaphore Bulkhead (wait 0) -> Circuit Breaker -> HTTP -> contract validation".
 */
class ResilienceCombinationTest {
    static final class SelectionRejected extends RuntimeException {}

    static final class BudgetExhausted extends RuntimeException {}

    enum Outcome { OK, FAILED, SELECTION_REJECTED, BULKHEAD_REJECTED, CIRCUIT_OPEN, BUDGET_EXHAUSTED }

    final CircuitBreaker breaker = CircuitBreaker.of("supplier-recheck", CircuitBreakerConfig.custom()
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED).slidingWindowSize(20)
            .minimumNumberOfCalls(10).failureRateThreshold(50)
            .slowCallDurationThreshold(Duration.ofMillis(400)).slowCallRateThreshold(50)
            // PROJECT_PLAN uses 10s; the test shortens only the open wait.
            .waitDurationInOpenState(Duration.ofMillis(100)).permittedNumberOfCallsInHalfOpenState(3)
            .automaticTransitionFromOpenToHalfOpenEnabled(false)
            .ignoreExceptions(SelectionRejected.class, BudgetExhausted.class)
            .build());
    final AtomicInteger physical = new AtomicInteger();

    Bulkhead bulkhead(int max) {
        return Bulkhead.of("supplier", BulkheadConfig.custom().maxConcurrentCalls(max).maxWaitDuration(Duration.ZERO).build());
    }

    Outcome call(Bulkhead bulkhead, BooleanSupplier budgetLeft, Callable<String> http) {
        if (!bulkhead.tryAcquirePermission()) {
            return Outcome.BULKHEAD_REJECTED;
        }
        try {
            if (!breaker.tryAcquirePermission()) {
                return Outcome.CIRCUIT_OPEN;
            }
            long start = breaker.getCurrentTimestamp();
            if (!budgetLeft.getAsBoolean()) {
                breaker.onError(0, breaker.getTimestampUnit(), new BudgetExhausted());
                return Outcome.BUDGET_EXHAUSTED;
            }
            try {
                physical.incrementAndGet();
                http.call();
                breaker.onSuccess(breaker.getCurrentTimestamp() - start, breaker.getTimestampUnit());
                return Outcome.OK;
            } catch (Exception e) {
                breaker.onError(breaker.getCurrentTimestamp() - start, breaker.getTimestampUnit(), e);
                return e instanceof SelectionRejected ? Outcome.SELECTION_REJECTED : Outcome.FAILED;
            }
        } finally {
            bulkhead.onComplete();
        }
    }

    void openThenWait() throws InterruptedException {
        breaker.transitionToOpenState();
        Thread.sleep(150);
    }

    @Test
    void openCircuitMakesNoPhysicalCallAndReturnsBulkheadPermit() {
        Bulkhead bulkhead = bulkhead(2);
        breaker.transitionToOpenState();
        assertThat(call(bulkhead, () -> true, () -> "x")).isEqualTo(Outcome.CIRCUIT_OPEN);
        assertThat(physical).hasValue(0);
        assertThat(bulkhead.getMetrics().getAvailableConcurrentCalls()).isEqualTo(2);
        assertThat(breaker.getMetrics().getNumberOfNotPermittedCalls()).isEqualTo(1);
    }

    @Test
    void failuresOpenAfterMinimumCallsAndSelectionErrorsAreNotSampled() {
        Bulkhead bulkhead = bulkhead(2);
        for (int i = 0; i < 10; i++) {
            assertThat(call(bulkhead, () -> true, () -> { throw new SelectionRejected(); }))
                    .isEqualTo(Outcome.SELECTION_REJECTED);
        }
        assertThat(breaker.getMetrics().getNumberOfBufferedCalls()).isZero();
        for (int i = 0; i < 9; i++) {
            call(bulkhead, () -> true, () -> { throw new IllegalStateException("503"); });
        }
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
        call(bulkhead, () -> true, () -> { throw new IllegalStateException("503"); });
        assertThat(breaker.getState()).isEqualTo(State.OPEN);
    }

    @Test
    void slowSuccessIsSampledAsSlow() {
        breaker.onSuccess(450, TimeUnit.MILLISECONDS);
        breaker.onSuccess(100, TimeUnit.MILLISECONDS);
        assertThat(breaker.getMetrics().getNumberOfSlowSuccessfulCalls()).isEqualTo(1);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
    }

    @Test
    void bulkheadRejectionInHalfOpenKeepsTrialPermits() throws Exception {
        Bulkhead bulkhead = bulkhead(1);
        openThenWait();
        CountDownLatch inCall = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Outcome> trial = pool.submit(() -> call(bulkhead, () -> true, () -> {
                inCall.countDown();
                release.await();
                return "ok";
            }));
            assertThat(inCall.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(breaker.getState()).isEqualTo(State.HALF_OPEN);
            for (int i = 0; i < 5; i++) {
                assertThat(call(bulkhead, () -> true, () -> "x")).isEqualTo(Outcome.BULKHEAD_REJECTED);
            }
            release.countDown();
            assertThat(trial.get(2, TimeUnit.SECONDS)).isEqualTo(Outcome.OK);
        } finally {
            pool.shutdownNow();
        }
        assertThat(call(bulkhead, () -> true, () -> "x")).isEqualTo(Outcome.OK);
        assertThat(call(bulkhead, () -> true, () -> "x")).isEqualTo(Outcome.OK);
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
        assertThat(physical).hasValue(3);
        assertThat(bulkhead.getMetrics().getAvailableConcurrentCalls()).isEqualTo(1);
    }

    @Test
    void ignoredBudgetExhaustionReturnsTrialPermitExactlyOnce() throws Exception {
        Bulkhead bulkhead = bulkhead(1);
        openThenWait();
        for (int i = 0; i < 5; i++) {
            assertThat(call(bulkhead, () -> false, () -> "x")).isEqualTo(Outcome.BUDGET_EXHAUSTED);
        }
        assertThat(breaker.getState()).isEqualTo(State.HALF_OPEN);
        assertThat(physical).hasValue(0);
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isFalse();
    }

    @Test
    void halfOpenFailureReopensAndSuccessCloses() throws Exception {
        Bulkhead bulkhead = bulkhead(1);
        openThenWait();
        for (int i = 0; i < 3; i++) {
            call(bulkhead, () -> true, () -> { throw new IllegalStateException("503"); });
        }
        assertThat(breaker.getState()).isEqualTo(State.OPEN);
        assertThat(call(bulkhead, () -> true, () -> "x")).isEqualTo(Outcome.CIRCUIT_OPEN);
        Thread.sleep(150);
        for (int i = 0; i < 3; i++) {
            assertThat(call(bulkhead, () -> true, () -> "x")).isEqualTo(Outcome.OK);
        }
        assertThat(breaker.getState()).isEqualTo(State.CLOSED);
    }

    @Test
    void concurrentCallsAreBoundedAndPermitsReturned() throws Exception {
        Bulkhead bulkhead = bulkhead(4);
        int callers = 20;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch attempted = new CountDownLatch(callers);
        CountDownLatch inCall = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger concurrent = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        List<Future<Outcome>> results = new ArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        return call(bulkhead, () -> true, () -> {
                            maxConcurrent.accumulateAndGet(concurrent.incrementAndGet(), Math::max);
                            inCall.countDown();
                            release.await();
                            concurrent.decrementAndGet();
                            return "ok";
                        });
                    } finally {
                        attempted.countDown();
                    }
                }));
            }
            start.countDown();
            assertThat(inCall.await(2, TimeUnit.SECONDS)).isTrue();
            while (attempted.getCount() > 4) {
                Thread.onSpinWait();
            }
            release.countDown();
            int ok = 0;
            int rejected = 0;
            for (Future<Outcome> result : results) {
                Outcome outcome = result.get(2, TimeUnit.SECONDS);
                ok += outcome == Outcome.OK ? 1 : 0;
                rejected += outcome == Outcome.BULKHEAD_REJECTED ? 1 : 0;
            }
            assertThat(ok).isEqualTo(4);
            assertThat(rejected).isEqualTo(16);
            assertThat(maxConcurrent).hasValue(4);
            assertThat(physical).hasValue(4);
            assertThat(bulkhead.getMetrics().getAvailableConcurrentCalls()).isEqualTo(4);
            assertThat(breaker.getMetrics().getNumberOfBufferedCalls()).isEqualTo(4);
        } finally {
            pool.shutdownNow();
        }
    }
}
