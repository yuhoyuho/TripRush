package com.triprush.detail.internal;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** detail 오케스트레이션: 필수 예산 초과 시 503·제휴사 미호출, 리뷰 예산 초과는 UNAVAILABLE, 과거 체크인은 숙소 확인 후. */
@Tag("critical")
class StayDetailServiceTest {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final StaySummary STAY = new StaySummary(42, "TripRush Hotel", "도심 숙소", SEOUL);
    static final StayConditions CONDITIONS = new StayConditions(LocalDate.parse("2026-12-20"), LocalDate.parse("2026-12-22"), 2);
    // 2026-12-08T09:00Z is 18:00 in Seoul.
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-08T09:00:00Z"), ZoneOffset.UTC);
    static final DeadlineProfile PROFILE = new DeadlineProfile(Duration.ofSeconds(1), Duration.ofMillis(850),
            Duration.ofMillis(200), Duration.ofMillis(150), Duration.ofMillis(550), Duration.ofMillis(100));

    final AtomicLong nanos = new AtomicLong(0);
    long stayLatency;
    long reviewLatency;
    RuntimeException stayFailure;
    RuntimeException reviewFailure;
    Optional<StaySummary> summary = Optional.of(STAY);
    Optional<SaleState> saleState = Optional.of(new SaleState(42, true, SEOUL));
    final List<Long> offerBudgets = new ArrayList<>();
    final List<String> calls = new ArrayList<>();

    final StayCatalog catalog = new StayCatalog() {
        @Override
        public Optional<StaySummary> findForDetail(long stayId) {
            calls.add("stay");
            nanos.addAndGet(stayLatency);
            if (stayFailure != null) {
                throw stayFailure;
            }
            return summary;
        }

        @Override
        public Optional<SaleState> currentSaleState(long stayId) {
            calls.add("saleState");
            nanos.addAndGet(stayLatency);
            if (stayFailure != null) {
                throw stayFailure;
            }
            return saleState;
        }
    };
    final ReviewSummaryQuery reviews = stayId -> {
        calls.add("review");
        nanos.addAndGet(reviewLatency);
        if (reviewFailure != null) {
            throw reviewFailure;
        }
        return Optional.of(new ReviewSummary(12, new BigDecimal("4.50")));
    };
    final OfferQuery offers = (stayId, conditions, remaining) -> {
        calls.add("offers");
        offerBudgets.add(remaining.getAsLong());
        return new OfferResult.SoldOut();
    };
    final PriceCheck priceCheck = (stayId, conditions, selection, displayed, remaining) -> {
        calls.add("priceCheck");
        offerBudgets.add(remaining.getAsLong());
        return new PriceCheckResult.InvalidSelection();
    };
    final StayDetailService service = new StayDetailService(catalog, reviews, offers, priceCheck, CLOCK, nanos::get, PROFILE);

    static long ms(long millis) {
        return TimeUnit.MILLISECONDS.toNanos(millis);
    }

    @Test
    void composesStayReviewsAndOffersSequentially() {
        stayLatency = ms(20);
        reviewLatency = ms(30);
        var outcome = (StayDetailService.DetailOutcome.Found) service.detail(42, CONDITIONS, 0);
        assertThat(outcome.stay()).isEqualTo(STAY);
        assertThat(outcome.reviews()).isEqualTo(new StayDetailService.Reviews.Available(12, new BigDecimal("4.50")));
        assertThat(outcome.offers()).isEqualTo(new OfferResult.SoldOut());
        assertThat(calls).containsExactly("stay", "review", "offers");
        // Supplier stage budget 550ms from its own start (50ms elapsed; overall end − reserve is 900ms away).
        assertThat(offerBudgets).containsExactly(ms(550));
    }

    @Test
    void stayLookupBeyondItsBudgetIsUnavailableWithoutOptionalCalls() {
        stayLatency = ms(201);
        assertThat(service.detail(42, CONDITIONS, 0)).isEqualTo(new StayDetailService.DetailOutcome.StayUnavailable());
        assertThat(calls).containsExactly("stay");
    }

    @Test
    void stayLookupFailureIsUnavailableWithoutOptionalCalls() {
        stayFailure = new IllegalStateException("db down");
        assertThat(service.detail(42, CONDITIONS, 0)).isEqualTo(new StayDetailService.DetailOutcome.StayUnavailable());
        assertThat(calls).containsExactly("stay");
    }

    @Test
    void missingStayIsNotFoundWithoutOptionalCalls() {
        summary = Optional.empty();
        assertThat(service.detail(42, CONDITIONS, 0)).isEqualTo(new StayDetailService.DetailOutcome.NotFound());
        assertThat(calls).containsExactly("stay");
    }

    @Test
    void pastCheckInUsesTheStayLocalDateAfterTheStayIsConfirmed() {
        // 18:00 in Seoul on 12-08; a 12-07 check-in is in the past there.
        var past = new StayConditions(LocalDate.parse("2026-12-07"), LocalDate.parse("2026-12-09"), 2);
        assertThat(service.detail(42, past, 0)).isEqualTo(new StayDetailService.DetailOutcome.PastCheckIn());
        var today = new StayConditions(LocalDate.parse("2026-12-08"), LocalDate.parse("2026-12-09"), 2);
        assertThat(service.detail(42, today, 0)).isInstanceOf(StayDetailService.DetailOutcome.Found.class);
        // At 23:30Z on 12-08 Seoul is already 12-09, so a 12-08 check-in is past there.
        var late = new StayDetailService(catalog, reviews, offers, priceCheck,
                Clock.fixed(Instant.parse("2026-12-08T23:30:00Z"), ZoneOffset.UTC), nanos::get, PROFILE);
        assertThat(late.detail(42, today, 0)).isEqualTo(new StayDetailService.DetailOutcome.PastCheckIn());
    }

    @Test
    void reviewFailureOrLatenessIsUnavailableButOffersStillRun() {
        reviewFailure = new IllegalStateException("db");
        var failed = (StayDetailService.DetailOutcome.Found) service.detail(42, CONDITIONS, 0);
        assertThat(failed.reviews()).isEqualTo(new StayDetailService.Reviews.Unavailable());
        reviewFailure = null;
        reviewLatency = ms(151);
        var late = (StayDetailService.DetailOutcome.Found) service.detail(42, CONDITIONS, 0);
        assertThat(late.reviews()).isEqualTo(new StayDetailService.Reviews.Unavailable());
        assertThat(calls).containsExactly("stay", "review", "offers", "stay", "review", "offers");
    }

    @Test
    void zeroOrMissingReviewsAreEmpty() {
        ReviewSummaryQuery none = stayId -> Optional.empty();
        ReviewSummaryQuery zero = stayId -> Optional.of(new ReviewSummary(0, null));
        for (ReviewSummaryQuery query : List.of(none, zero)) {
            var svc = new StayDetailService(catalog, query, offers, priceCheck, CLOCK, nanos::get, PROFILE);
            var found = (StayDetailService.DetailOutcome.Found) svc.detail(42, CONDITIONS, 0);
            assertThat(found.reviews()).isEqualTo(new StayDetailService.Reviews.Empty());
        }
    }

    @Test
    void priceCheckSkipsTheSupplierForInactiveMissingFailedOrPast() {
        Money displayed = Money.parse("240000", "KRW", Money.BASIS);
        Selection selection = new Selection("room-1", "rate-1");
        saleState = Optional.of(new SaleState(42, false, SEOUL));
        assertThat(service.priceCheck(42, CONDITIONS, selection, displayed, 0))
                .isEqualTo(new StayDetailService.PriceCheckOutcome.NotFound());
        saleState = Optional.empty();
        assertThat(service.priceCheck(42, CONDITIONS, selection, displayed, 0))
                .isEqualTo(new StayDetailService.PriceCheckOutcome.NotFound());
        saleState = Optional.of(new SaleState(42, true, SEOUL));
        stayLatency = ms(201);
        assertThat(service.priceCheck(42, CONDITIONS, selection, displayed, 0))
                .isEqualTo(new StayDetailService.PriceCheckOutcome.StayUnavailable());
        stayLatency = 0;
        var past = new StayConditions(LocalDate.parse("2026-12-07"), LocalDate.parse("2026-12-09"), 2);
        assertThat(service.priceCheck(42, past, selection, displayed, 0))
                .isEqualTo(new StayDetailService.PriceCheckOutcome.PastCheckIn());
        assertThat(calls).doesNotContain("priceCheck", "stay", "review");

        assertThat(service.priceCheck(42, CONDITIONS, selection, displayed, nanos.get())).isEqualTo(
                new StayDetailService.PriceCheckOutcome.Checked(new PriceCheckResult.InvalidSelection()));
        // Price-check overall 850ms: supplier stage min(550, 850 − 100) = 550ms; it never reads the review table.
        assertThat(offerBudgets).containsExactly(ms(550));
    }
}
