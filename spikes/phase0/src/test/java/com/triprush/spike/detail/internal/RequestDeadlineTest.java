package com.triprush.spike.detail.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** §14.2 request-deadline: monotonic budget, stage deadlines, bounded execution, late results and residual work. */
class RequestDeadlineTest {
    static final long MS = 1_000_000L;
    final AtomicLong clock = new AtomicLong(5_000 * MS);

    RequestDeadline detail() {
        return new RequestDeadline(clock::get, 1_000 * MS, 100 * MS);
    }

    @Test
    void remainingIsBudgetMinusElapsedAndNeverNegative() {
        RequestDeadline deadline = detail();
        clock.addAndGet(300 * MS);
        assertThat(deadline.remainingNanos()).isEqualTo(700 * MS);
        clock.addAndGet(2_000 * MS);
        assertThat(deadline.remainingNanos()).isZero();
    }

    @Test
    void stageEndIsEarlierOfStageBudgetAndOverallMinusReserve() {
        RequestDeadline deadline = detail();
        clock.addAndGet(50 * MS);
        assertThat(deadline.startStage(200 * MS).remainingNanos()).isEqualTo(200 * MS);
        clock.addAndGet(250 * MS);
        assertThat(deadline.startStage(550 * MS).remainingNanos()).isEqualTo(550 * MS);
        clock.addAndGet(400 * MS);
        // At 700ms a 550ms supplier stage is capped by 1000 - 100 reserve.
        assertThat(deadline.startStage(550 * MS).remainingNanos()).isEqualTo(200 * MS);
    }

    @Test
    void sequentialStagesShareOneOverallDeadline() {
        RequestDeadline deadline = detail();
        clock.addAndGet(200 * MS);
        RequestDeadline.Stage review = deadline.startStage(150 * MS);
        clock.addAndGet(150 * MS);
        assertThat(review.canStart(1)).isFalse();
        RequestDeadline.Stage supplier = deadline.startStage(550 * MS);
        assertThat(supplier.remainingNanos()).isEqualTo(550 * MS);
        clock.addAndGet(500 * MS);
        assertThat(supplier.canStart(60 * MS)).isFalse();
        assertThat(supplier.canStart(50 * MS)).isTrue();
    }

    @Test
    void budgetsMustBePositiveWithSmallerReserve() {
        assertThatThrownBy(() -> new RequestDeadline(clock::get, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RequestDeadline(clock::get, 100, 100)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void boundedExecutorRejectsAndExpiredQueuedWorkStartsNoIo() throws Exception {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger ioStarted = new AtomicInteger();
        RequestDeadline deadline = detail();
        RequestDeadline.Stage stage = deadline.startStage(550 * MS);
        try {
            Future<?> running = executor.submit(() -> {
                release.await();
                return null;
            });
            Future<?> queued = executor.submit(() -> {
                if (stage.canStart(10 * MS)) {
                    ioStarted.incrementAndGet();
                }
            });
            assertThatThrownBy(() -> executor.submit(() -> ioStarted.incrementAndGet()))
                    .isInstanceOf(RejectedExecutionException.class);
            clock.addAndGet(1_000 * MS);
            release.countDown();
            running.get(2, TimeUnit.SECONDS);
            queued.get(2, TimeUnit.SECONDS);
            assertThat(ioStarted).hasValue(0);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void lateResultIsDiscardedWhileResidualWorkIsObservedToFinish() throws Exception {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch cleaned = new CountDownLatch(1);
        try {
            Future<String> work = executor.submit(() -> {
                try {
                    release.await();
                    return "late-offer";
                } finally {
                    cleaned.countDown();
                }
            });
            String adopted;
            try {
                adopted = work.get(50, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                adopted = "UNKNOWN";
            }
            assertThat(adopted).isEqualTo("UNKNOWN");
            assertThat(cleaned.getCount()).isEqualTo(1);
            release.countDown();
            assertThat(cleaned.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(work.get()).isEqualTo("late-offer");
        } finally {
            executor.shutdownNow();
        }
    }
}
