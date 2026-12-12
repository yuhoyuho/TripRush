package com.triprush.spike.detail.internal;

import com.triprush.spike.catalog.StayCatalog;
import com.triprush.spike.offer.PriceCheck;
import com.triprush.spike.review.ReviewSummaryQuery;
import org.springframework.stereotype.Component;

/** Wiring only: proves detail may depend on the three public APIs. */
@Component
class DetailOrchestrator {
    final StayCatalog catalog;
    final ReviewSummaryQuery reviews;
    final java.util.Optional<PriceCheck> priceCheck;

    DetailOrchestrator(StayCatalog catalog, ReviewSummaryQuery reviews, java.util.Optional<PriceCheck> priceCheck) {
        this.catalog = catalog;
        this.reviews = reviews;
        this.priceCheck = priceCheck;
    }
}
