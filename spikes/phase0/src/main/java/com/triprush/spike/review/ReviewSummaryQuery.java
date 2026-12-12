package com.triprush.spike.review;

import java.math.BigDecimal;
import java.util.Optional;

/** Public review API: one summary row per stay. */
public interface ReviewSummaryQuery {
    Optional<ReviewSummary> find(long stayId);

    record ReviewSummary(long count, BigDecimal averageRating) {}
}
