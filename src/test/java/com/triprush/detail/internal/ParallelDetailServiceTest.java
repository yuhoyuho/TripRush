package com.triprush.detail.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.triprush.catalog.SaleState;
import com.triprush.catalog.StayCatalog;
import com.triprush.catalog.StaySummary;
import com.triprush.offer.Money;
import com.triprush.offer.OfferItem;
import com.triprush.offer.OfferQuery;
import com.triprush.offer.OfferResult;
import com.triprush.offer.PriceCheck;
import com.triprush.offer.PriceCheckResult;
import com.triprush.offer.StayConditions;
import com.triprush.review.ReviewSummary;
import com.triprush.review.ReviewSummaryQuery;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * PROJECT_PLAN 8 and 10 (Concurrency Test) for comparison group 5: reviews and offers overlap on separate bounded
 * executors under one RequestDeadline. Real threads and the real monotonic clock; ordering uses latches, and every
 * wait is bounded. Covers overlap, partial failure, per-area deadlines that a waiting caller cannot extend,
 * discarded late results, queue rejection, expired queued work that starts no I/O, MDC propagation and clearing,
 * and the return of executor threads after abandoned work finishes.
 */
@Tag("critical")
@Tag("concurrency")
class ParallelDetailServiceTest {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final StaySummary STAY = new StaySummary(42, "TripRush Hotel", "도심 숙소", SEOUL);
    static final StayConditions CONDITIONS = new StayConditions(LocalDate.parse("2026-12-20"), LocalDate.parse("2026-12-22"), 2);
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-08T09:00:00Z"), ZoneOffset.UTC);
    /** Target profile (RESILIENCE_POLICY 예산): overall 1s, stay 200, review 150, supplier 550, reserve 100. */
    static final DeadlineProfile PROFILE = new DeadlineProfile(Duration.ofSeconds(1), Duration.ofMillis(850),
            Duration.ofMillis(200), Duration.ofMillis(150), Duration.ofMillis(550), Duration.ofMillis(100));
    static final OfferResult AVAILABLE = new OfferResult.Available(List.of(new OfferItem("room-1", "rate-1",
            Money.parse("240000", "KRW", Money.BASIS))));
    static final StayDetailService.Reviews REVIEWS_12 = new StayDetailService.Reviews.Available(12, new BigDecimal("4.50"));

    final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    final List<String> threads = new CopyOnWriteArrayList<>();
    final Map<String, String> seenRequestIds = new ConcurrentHashMap<>();
    final AtomicInteger reviewCalls = new AtomicInteger();
    final AtomicInteger offerCalls = new AtomicInteger();
    volatile Supplier<Optional<ReviewSummary>> reviewBehaviour = () -> Optional.of(new ReviewSummary(12, new BigDecimal("4.50")));
    volatile Supplier<OfferResult> offerBehaviour = () -> AVAILABLE;
    ParallelLookups lookups;

    final StayCatalog catalog = new StayCatalog() {
        @Override
        public Optional<StaySummary> findForDetail(long stayId) {
            return Optional.of(STAY);
        }

        @Override
        public Optional<SaleState> currentSaleState(long stayId) {
            return Optional.of(new SaleState(stayId, true, SEOUL));
        }
    };
    final ReviewSummaryQuery reviews = stayId -> {
        reviewCalls.incrementAndGet();
        threads.add(Thread.currentThread().getName());
        seenRequestIds.put("review", String.valueOf(MDC.get("requestId")));
        return reviewBehaviour.get();
    };
    final OfferQuery offers = (stayId, conditions, remaining) -> {
        offerCalls.incrementAndGet();
        threads.add(Thread.currentThread().getName());
        seenRequestIds.put("supplier", String.valueOf(MDC.get("requestId")));
        return offerBehaviour.get();
    };
    final PriceCheck priceCheck = (stayId, conditions, selection, displayed, remaining) -> new PriceCheckResult.InvalidSelection();

    StayDetailService service(ParallelLookups.Limits limits) {
        lookups = new ParallelLookups(limits, System::nanoTime, registry);
        return new StayDetailService(catalog, reviews, offers, priceCheck, CLOCK, System::nanoTime, PROFILE, lookups);
    }

    StayDetailService service() {
        return service(new ParallelLookups.Limits(2, 4, 2, 4));
    }

    @AfterEach
    void close() {
        MDC.clear();
        if (lookups != null) {
            lookups.close();
        }
    }

    static StayDetailService.DetailOutcome.Found detail(StayDetailService service) {
        return (StayDetailService.DetailOutcome.Found) service.detail(42, CONDITIONS, System.nanoTime());
    }

    double lookups(String area, String result) {
        var counter = registry.find("triprush.detail.lookups").tag("area", area).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    static long elapsedMillis(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    /** Holds the single thread of {@code area} until {@code release}; returns once it is running. */
    void occupy(ParallelLookups.Area area, CountDownLatch release) throws InterruptedException {
        CountDownLatch running = new CountDownLatch(1);
        RequestDeadline far = new RequestDeadline(System::nanoTime, System.nanoTime(), TimeUnit.SECONDS.toNanos(10), 0);
        lookups.submit(area, far.startStage(TimeUnit.SECONDS.toNanos(10)), () -> {
            running.countDown();
            await(release);
            return null;
        }, miss -> null);
        assertThat(running.await(1, TimeUnit.SECONDS)).isTrue();
    }

    /** Each area holds until the other has started: completes only when the two really overlap. */
    @Test
    void reviewsAndOffersOverlapOnSeparateExecutors() {
        CountDownLatch bothStarted = new CountDownLatch(2);
        Runnable meet = () -> {
            bothStarted.countDown();
            await(bothStarted);
        };
        reviewBehaviour = () -> {
            meet.run();
            return Optional.of(new ReviewSummary(12, new BigDecimal("4.50")));
        };
        offerBehaviour = () -> {
            meet.run();
            return AVAILABLE;
        };
        var found = detail(service());
        assertThat(found.reviews()).isEqualTo(REVIEWS_12);
        assertThat(found.offers()).isEqualTo(AVAILABLE);
        assertThat(threads).anyMatch(name -> name.startsWith("detail-review-"))
                .anyMatch(name -> name.startsWith("detail-supplier-"))
                .noneMatch(name -> name.equals(Thread.currentThread().getName()));
        assertThat(lookups("review", "adopted")).isEqualTo(1);
        assertThat(lookups("supplier", "adopted")).isEqualTo(1);
    }

    @Test
    void eachAreaFailsOnItsOwn() {
        StayDetailService service = service();
        reviewBehaviour = () -> {
            throw new IllegalStateException("review db down");
        };
        var reviewDown = detail(service);
        assertThat(reviewDown.reviews()).isEqualTo(new StayDetailService.Reviews.Unavailable());
        assertThat(reviewDown.offers()).isEqualTo(AVAILABLE);

        reviewBehaviour = () -> Optional.of(new ReviewSummary(12, new BigDecimal("4.50")));
        offerBehaviour = () -> {
            throw new IllegalStateException("unexpected adapter fault");
        };
        var supplierDown = detail(service);
        assertThat(supplierDown.reviews()).isEqualTo(REVIEWS_12);
        assertThat(supplierDown.offers()).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.SUPPLIER_FAILURE));
        assertThat(lookups("supplier", "failed")).isEqualTo(1);

        // Both optional areas down together: both fall back, the stay itself is still found.
        reviewBehaviour = () -> {
            throw new IllegalStateException("review db down");
        };
        var both = detail(service);
        assertThat(both.reviews()).isEqualTo(new StayDetailService.Reviews.Unavailable());
        assertThat(both.offers()).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.SUPPLIER_FAILURE));
    }

    /** The review stage (150ms) ends first; the supplier answer that is ready meanwhile is kept. */
    @Test
    void aSlowReviewDoesNotDropTheSupplierResult() throws InterruptedException {
        StayDetailService service = service();
        CountDownLatch releaseReview = new CountDownLatch(1);
        reviewBehaviour = () -> {
            await(releaseReview);
            return Optional.of(new ReviewSummary(12, new BigDecimal("4.50")));
        };
        long start = System.nanoTime();
        var found = detail(service);
        long took = elapsedMillis(start);
        assertThat(found.reviews()).isEqualTo(new StayDetailService.Reviews.Unavailable());
        assertThat(found.offers()).isEqualTo(AVAILABLE);
        assertThat(took).isBetween(140L, 400L);
        assertThat(lookups("review", "timeout")).isEqualTo(1);
        releaseReview.countDown();
        awaitIdle(ParallelLookups.Area.REVIEW);
    }

    /** The supplier stage ends at submission + 550ms regardless of the review wait; its late answer is discarded. */
    @Test
    void aSlowSupplierEndsAtItsOwnStageAndTheLateResultIsDiscarded() throws InterruptedException {
        StayDetailService service = service();
        CountDownLatch releaseSupplier = new CountDownLatch(1);
        CountDownLatch supplierReturned = new CountDownLatch(1);
        offerBehaviour = () -> {
            await(releaseSupplier);
            supplierReturned.countDown();
            return AVAILABLE;
        };
        reviewBehaviour = () -> {
            sleep(100);
            return Optional.of(new ReviewSummary(12, new BigDecimal("4.50")));
        };
        long start = System.nanoTime();
        var found = detail(service);
        long took = elapsedMillis(start);
        assertThat(found.offers()).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.BUDGET_EXHAUSTED));
        assertThat(found.reviews()).isEqualTo(REVIEWS_12);
        // 550ms from submission, not 100 (review) + 550.
        assertThat(took).isBetween(530L, 640L);
        assertThat(lookups("supplier", "timeout")).isEqualTo(1);
        // The running task is not interrupted; once it returns, its answer goes nowhere and the thread is free.
        assertThat(lookups.activeCount(ParallelLookups.Area.SUPPLIER)).isEqualTo(1);
        releaseSupplier.countDown();
        assertThat(supplierReturned.await(1, TimeUnit.SECONDS)).isTrue();
        awaitIdle(ParallelLookups.Area.SUPPLIER);
        assertThat(lookups("supplier", "adopted")).isZero();
    }

    /** Queue full at submission: that area fails at once without calling its module; the other area is unaffected. */
    @Test
    void aFullQueueRejectsOnlyThatArea() throws InterruptedException {
        StayDetailService service = service(new ParallelLookups.Limits(2, 4, 1, 1));
        CountDownLatch release = new CountDownLatch(1);
        occupy(ParallelLookups.Area.SUPPLIER, release);
        RequestDeadline far = new RequestDeadline(System::nanoTime, System.nanoTime(), TimeUnit.SECONDS.toNanos(10), 0);
        lookups.submit(ParallelLookups.Area.SUPPLIER, far.startStage(TimeUnit.SECONDS.toNanos(10)), () -> null, miss -> null);

        long start = System.nanoTime();
        var found = detail(service);
        assertThat(elapsedMillis(start)).isLessThan(100L);
        assertThat(found.offers()).isEqualTo(new OfferResult.Unknown(OfferResult.Reason.SUPPLIER_FAILURE));
        assertThat(found.reviews()).isEqualTo(REVIEWS_12);
        assertThat(offerCalls).hasValue(0);
        assertThat(lookups("supplier", "rejected")).isEqualTo(1);
        release.countDown();
        awaitIdle(ParallelLookups.Area.SUPPLIER);
    }

    /** Queued behind a blocked thread past the stage end: the caller stops at the stage end and the task is removed. */
    @Test
    void aQueuedLookupPastItsStageIsRemovedAndNeverCalled() throws InterruptedException {
        StayDetailService service = service(new ParallelLookups.Limits(1, 4, 2, 4));
        CountDownLatch release = new CountDownLatch(1);
        occupy(ParallelLookups.Area.REVIEW, release);
        long start = System.nanoTime();
        var found = detail(service);
        assertThat(elapsedMillis(start)).isBetween(140L, 400L);
        assertThat(found.reviews()).isEqualTo(new StayDetailService.Reviews.Unavailable());
        assertThat(found.offers()).isEqualTo(AVAILABLE);
        assertThat(lookups("review", "timeout")).isEqualTo(1);
        assertThat(lookups.queuedCount(ParallelLookups.Area.REVIEW)).isZero();
        release.countDown();
        awaitIdle(ParallelLookups.Area.REVIEW);
        assertThat(reviewCalls).hasValue(0);
    }

    /** Not awaited before it was dequeued after its stage end: the task re-checks and skips its work. */
    @Test
    void workDequeuedAfterTheStageEndStartsNoIo() throws InterruptedException {
        service(new ParallelLookups.Limits(1, 4, 1, 4));
        CountDownLatch release = new CountDownLatch(1);
        occupy(ParallelLookups.Area.REVIEW, release);
        AtomicInteger started = new AtomicInteger();
        RequestDeadline shortDeadline = new RequestDeadline(System::nanoTime, System.nanoTime(),
                TimeUnit.MILLISECONDS.toNanos(20), 0);
        var queued = lookups.submit(ParallelLookups.Area.REVIEW, shortDeadline.startStage(TimeUnit.MILLISECONDS.toNanos(20)),
                () -> {
                    started.incrementAndGet();
                    return "io";
                }, ParallelLookups.Miss::name);
        sleep(50);
        release.countDown();
        awaitIdle(ParallelLookups.Area.REVIEW);
        assertThat(queued.await()).isEqualTo("EXPIRED_BEFORE_START");
        assertThat(started).hasValue(0);
        assertThat(lookups("review", "expired_before_start")).isEqualTo(1);
    }

    /** The request ID reaches both tasks explicitly; worker threads hold no context afterwards. */
    @Test
    void requestContextIsPassedExplicitlyAndClearedAfterwards() {
        StayDetailService service = service(new ParallelLookups.Limits(1, 4, 1, 4));
        MDC.put("requestId", "req-1");
        detail(service);
        assertThat(seenRequestIds).containsEntry("review", "req-1").containsEntry("supplier", "req-1");
        assertThat(MDC.get("requestId")).isEqualTo("req-1");

        // A later request without context, on the same single threads, finds nothing left behind.
        MDC.clear();
        detail(service);
        assertThat(seenRequestIds).containsEntry("review", "null").containsEntry("supplier", "null");
    }

    @Test
    void sequentialModeStaysOnTheRequestThread() {
        var sequential = new StayDetailService(catalog, reviews, offers, priceCheck, CLOCK, System::nanoTime, PROFILE);
        var found = (StayDetailService.DetailOutcome.Found) sequential.detail(42, CONDITIONS, System.nanoTime());
        assertThat(found.offers()).isEqualTo(AVAILABLE);
        assertThat(threads).containsOnly(Thread.currentThread().getName());
    }

    void awaitIdle(ParallelLookups.Area area) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (lookups.activeCount(area) > 0 || lookups.queuedCount(area) > 0) {
            assertThat(System.nanoTime()).as("executor drained").isLessThan(end);
            Thread.sleep(5);
        }
    }

    static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
