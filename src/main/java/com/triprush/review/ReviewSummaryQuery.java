package com.triprush.review;

import java.util.Optional;

/** Public review API: the per-stay summary row, empty when none exists. Database failures propagate. */
public interface ReviewSummaryQuery {
    Optional<ReviewSummary> find(long stayId);
}
