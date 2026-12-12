package com.triprush.review;

import java.math.BigDecimal;

/** Review count and average rating; the rating is null exactly when the count is zero (DATA_MODEL 불변식). */
public record ReviewSummary(long count, BigDecimal averageRating) {
}
