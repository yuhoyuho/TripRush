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
 * Detail orchestration. The required stay lookup always runs first on the request thread; local failures stop before
 * any optional work (DOMAIN_RULES 판단표 2~4). The optional areas then run either sequentially (comparison groups 1-4:
 * reviews, then the supplier, on the request thread) or in parallel (group 5: both submitted to {@link ParallelLookups}
 * at once under the same {@link RequestDeadline}). Price re-check stays sequential in both modes. detail opens no
 * transaction; each module's read transaction ends inside its own call, so the supplier call runs outside any.
 */
class StayDetailService {
    private final StayCatalog catalog;
    private final ReviewSummaryQuery reviews;
    private final OfferQuery offers;
    private final PriceCheck priceCheck;
    private final Clock clock;
    private final LongSupplier nanoClock;
    private final DeadlineProfile profile;
    private final ParallelLookups parallel;

    StayDetailService(StayCatalog catalog, ReviewSummaryQuery reviews, OfferQuery offers, PriceCheck priceCheck,
            Clock clock, LongSupplier nanoClock, DeadlineProfile profile) {
        this(catalog, reviews, offers, priceCheck, clock, nanoClock, profile, null);
    }

    /** {@code parallel == null} selects sequential execution of the optional areas. */
    StayDetailService(StayCatalog catalog, ReviewSummaryQuery reviews, OfferQuery offers, PriceCheck priceCheck,
            Clock clock, LongSupplier nanoClock, DeadlineProfile profile, ParallelLookups parallel) {
        this.catalog = catalog;
        this.reviews = reviews;
        this.offers = offers;
        this.priceCheck = priceCheck;
        this.clock = clock;
        this.nanoClock = nanoClock;
        this.profile = profile;
        this.parallel = parallel;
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
        if (parallel != null) {
            return parallelOptionalAreas(stay.get(), stayId, conditions, deadline);
        }
        Reviews reviewState = reviews(stayId, deadline.startStage(profile.review().toNanos()));
        RequestDeadline.Stage supplierStage = deadline.startStage(profile.supplier().toNanos());
        OfferResult offerResult = offers.find(stayId, conditions, supplierStage::remainingNanos);
        return new DetailOutcome.Found(stay.get(), offerResult, reviewState);
    }

    /**
     * Group 5: both stages start at submission, each against the shared overall end. Each area falls back on its own:
     * reviews to UNAVAILABLE, offers to UNKNOWN (BUDGET_EXHAUSTED when time ran out, SUPPLIER_FAILURE when the
     * executor rejected or the work failed). Waiting for reviews first never extends the supplier stage, which
     * keeps its own absolute end.
     */
    private DetailOutcome parallelOptionalAreas(StaySummary stay, long stayId, StayConditions conditions,
            RequestDeadline deadline) {
        RequestDeadline.Stage supplierStage = deadline.startStage(profile.supplier().toNanos());
        ParallelLookups.Lookup<OfferResult> offerLookup = parallel.submit(ParallelLookups.Area.SUPPLIER, supplierStage,
                () -> offers.find(stayId, conditions, supplierStage::remainingNanos), StayDetailService::offerMiss);
        RequestDeadline.Stage reviewStage = deadline.startStage(profile.review().toNanos());
        ParallelLookups.Lookup<Reviews> reviewLookup = parallel.submit(ParallelLookups.Area.REVIEW, reviewStage,
                () -> reviews(stayId, reviewStage), miss -> new Reviews.Unavailable());
        Reviews reviewState = reviewLookup.await();
        OfferResult offerResult = offerLookup.await();
        return new DetailOutcome.Found(stay, offerResult, reviewState);
    }

    private static OfferResult offerMiss(ParallelLookups.Miss miss) {
        return new OfferResult.Unknown(switch (miss) {
            case EXPIRED_BEFORE_START, TIMEOUT, INTERRUPTED -> OfferResult.Reason.BUDGET_EXHAUSTED;
            case REJECTED, FAILED -> OfferResult.Reason.SUPPLIER_FAILURE;
        });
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
