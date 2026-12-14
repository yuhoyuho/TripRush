package com.triprush.detail.internal;

import com.triprush.review.ReviewSummary;
import com.triprush.review.ReviewSummaryQuery;
import java.time.Duration;
import java.util.Optional;

/**
 * Experiment-only review latency for the Phase 4 Parallel Query Test (PROJECT_PLAN 9.2 "지연 R"). The review query
 * takes about 1ms on the experiment data, so the overlap of the two optional areas is only observable with a
 * controlled delay. The delay is applied before the module call, outside any transaction, so it holds no DB
 * connection (same placement as the Phase 3 loader delay). Disabled ({@code 0ms}) by default.
 */
final class ExperimentReviewDelay implements ReviewSummaryQuery {
    private final ReviewSummaryQuery delegate;
    private final long delayNanos;

    private ExperimentReviewDelay(ReviewSummaryQuery delegate, long delayNanos) {
        this.delegate = delegate;
        this.delayNanos = delayNanos;
    }

    static ReviewSummaryQuery wrap(ReviewSummaryQuery delegate, Duration delay) {
        if (delay.isNegative() || delay.compareTo(Duration.ofSeconds(1)) > 0) {
            throw new IllegalArgumentException("triprush.experiment.review-delay must be within 0..1s");
        }
        return delay.isZero() ? delegate : new ExperimentReviewDelay(delegate, delay.toNanos());
    }

    @Override
    public Optional<ReviewSummary> find(long stayId) {
        try {
            Thread.sleep(Duration.ofNanos(delayNanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("review delay interrupted", e);
        }
        return delegate.find(stayId);
    }
}
