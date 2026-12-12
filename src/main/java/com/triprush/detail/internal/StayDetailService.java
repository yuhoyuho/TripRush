package com.triprush.detail.internal;

import com.triprush.catalog.SaleState;
import com.triprush.catalog.StayCatalog;
import com.triprush.catalog.StaySummary;
import com.triprush.offer.Money;
import com.triprush.offer.OfferQuery;
import com.triprush.offer.OfferResult;
import com.triprush.offer.PriceCheck;
import com.triprush.offer.PriceCheckResult;
import com.triprush.offer.Selection;
import com.triprush.offer.StayConditions;
import com.triprush.review.ReviewSummary;
import com.triprush.review.ReviewSummaryQuery;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * Sequential orchestration (comparison group 1): required stay lookup, then reviews, then the supplier. detail opens no
 * transaction; each module's read transaction ends before the next step, so the supplier call runs outside any.
 * Local failures stop before the supplier (DOMAIN_RULES 판단표 2~4).
 */
class StayDetailService {
    private final StayCatalog catalog;
    private final ReviewSummaryQuery reviews;
    private final OfferQuery offers;
    private final PriceCheck priceCheck;
    private final Clock clock;
    private final LongSupplier nanoClock;
    private final DeadlineProfile profile;

    StayDetailService(StayCatalog catalog, ReviewSummaryQuery reviews, OfferQuery offers, PriceCheck priceCheck,
            Clock clock, LongSupplier nanoClock, DeadlineProfile profile) {
        this.catalog = catalog;
        this.reviews = reviews;
        this.offers = offers;
        this.priceCheck = priceCheck;
        this.clock = clock;
        this.nanoClock = nanoClock;
        this.profile = profile;
    }

    sealed interface Reviews {
        record Available(long count, BigDecimal averageRating) implements Reviews {
        }

        record Empty() implements Reviews {
        }

        record Unavailable() implements Reviews {
        }
    }

    sealed interface DetailOutcome {
        record Found(StaySummary stay, OfferResult offers, Reviews reviews) implements DetailOutcome {
        }

        record NotFound() implements DetailOutcome {
        }

        record StayUnavailable() implements DetailOutcome {
        }

        record PastCheckIn() implements DetailOutcome {
        }
    }

    sealed interface PriceCheckOutcome {
        record Checked(PriceCheckResult result) implements PriceCheckOutcome {
        }

        record NotFound() implements PriceCheckOutcome {
        }

        record StayUnavailable() implements PriceCheckOutcome {
        }

        record PastCheckIn() implements PriceCheckOutcome {
        }
    }

    DetailOutcome detail(long stayId, StayConditions conditions, long entryNanos) {
        RequestDeadline deadline = new RequestDeadline(nanoClock, entryNanos, profile.detailOverall().toNanos(),
                profile.reserve().toNanos());
        RequestDeadline.Stage stayStage = deadline.startStage(profile.stay().toNanos());
        if (!stayStage.canStart(0)) {
            return new DetailOutcome.StayUnavailable();
        }
        Optional<StaySummary> stay;
        try {
            stay = catalog.findForDetail(stayId);
        } catch (RuntimeException e) {
            return new DetailOutcome.StayUnavailable();
        }
        if (stayStage.expired()) {
            return new DetailOutcome.StayUnavailable();
        }
        if (stay.isEmpty()) {
            return new DetailOutcome.NotFound();
        }
        if (isPast(conditions.checkIn(), stay.get().timeZone())) {
            return new DetailOutcome.PastCheckIn();
        }
        Reviews reviewState = reviews(stayId, deadline.startStage(profile.review().toNanos()));
        RequestDeadline.Stage supplierStage = deadline.startStage(profile.supplier().toNanos());
        OfferResult offerResult = offers.find(stayId, conditions, supplierStage::remainingNanos);
        return new DetailOutcome.Found(stay.get(), offerResult, reviewState);
    }

    PriceCheckOutcome priceCheck(long stayId, StayConditions conditions, Selection selection, Money displayedPrice,
            long entryNanos) {
        RequestDeadline deadline = new RequestDeadline(nanoClock, entryNanos, profile.priceCheckOverall().toNanos(),
                profile.reserve().toNanos());
        RequestDeadline.Stage stayStage = deadline.startStage(profile.stay().toNanos());
        if (!stayStage.canStart(0)) {
            return new PriceCheckOutcome.StayUnavailable();
        }
        Optional<SaleState> state;
        try {
            // Cache bypass: the current sale state is read from the database (CACHE_POLICY 재확인 우회).
            state = catalog.currentSaleState(stayId);
        } catch (RuntimeException e) {
            return new PriceCheckOutcome.StayUnavailable();
        }
        if (stayStage.expired()) {
            return new PriceCheckOutcome.StayUnavailable();
        }
        if (state.isEmpty() || !state.get().active()) {
            return new PriceCheckOutcome.NotFound();
        }
        if (isPast(conditions.checkIn(), state.get().timeZone())) {
            return new PriceCheckOutcome.PastCheckIn();
        }
        RequestDeadline.Stage supplierStage = deadline.startStage(profile.supplier().toNanos());
        return new PriceCheckOutcome.Checked(
                priceCheck.check(stayId, conditions, selection, displayedPrice, supplierStage::remainingNanos));
    }

    private Reviews reviews(long stayId, RequestDeadline.Stage stage) {
        if (!stage.canStart(0)) {
            return new Reviews.Unavailable();
        }
        Optional<ReviewSummary> summary;
        try {
            summary = reviews.find(stayId);
        } catch (RuntimeException e) {
            return new Reviews.Unavailable();
        }
        if (stage.expired()) {
            return new Reviews.Unavailable();
        }
        return summary.filter(s -> s.count() > 0)
                .<Reviews>map(s -> new Reviews.Available(s.count(), s.averageRating()))
                .orElseGet(Reviews.Empty::new);
    }

    private boolean isPast(LocalDate checkIn, ZoneId timeZone) {
        return checkIn.isBefore(LocalDate.now(clock.withZone(timeZone)));
    }
}
