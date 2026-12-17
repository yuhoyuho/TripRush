package com.triprush.detail.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.triprush.catalog.StaySummary;
import com.triprush.offer.OfferResult;
import com.triprush.offer.PriceCheckResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** PROJECT_PLAN 9.4: outcome counters use finite tags only and keep the API result categories apart. */
@Tag("performance")
class ApiOutcomeMetricsTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ApiOutcomeMetrics metrics = new ApiOutcomeMetrics(registry);
    private static final StaySummary STAY = new StaySummary(7, "stay", "desc", ZoneId.of("Asia/Seoul"));

    @Test
    void detailOutcomesAreCountedByResultAndAreaState() {
        metrics.detail(new StayDetailService.DetailOutcome.Found(STAY, new OfferResult.SoldOut(),
                new StayDetailService.Reviews.Available(3, new BigDecimal("4.5"))));
        metrics.detail(new StayDetailService.DetailOutcome.Found(STAY,
                new OfferResult.Unknown(OfferResult.Reason.SUPPLIER_FAILURE), new StayDetailService.Reviews.Empty()));
        metrics.detail(new StayDetailService.DetailOutcome.Found(STAY,
                new OfferResult.Unknown(OfferResult.Reason.BUDGET_EXHAUSTED), new StayDetailService.Reviews.Empty()));
        metrics.detail(new StayDetailService.DetailOutcome.NotFound());
        metrics.detail(new StayDetailService.DetailOutcome.StayUnavailable());

        assertThat(detail("FOUND", "SOLD_OUT", "AVAILABLE")).isEqualTo(1);
        // Unknown reasons share one series: the reason is a supplier-side detail counted by the offer module.
        assertThat(detail("FOUND", "UNKNOWN", "EMPTY")).isEqualTo(2);
        assertThat(detail("NOT_FOUND", "NONE", "NONE")).isEqualTo(1);
        assertThat(detail("STAY_UNAVAILABLE", "NONE", "NONE")).isEqualTo(1);
        assertThat(tagKeys(ApiOutcomeMetrics.DETAIL)).containsExactlyInAnyOrder("result", "offers", "reviews");
    }

    @Test
    void priceCheckOutcomesSeparateSoldOutFromUnavailable() {
        metrics.priceCheck(new StayDetailService.PriceCheckOutcome.Checked(
                new PriceCheckResult.SoldOut(PriceCheckResult.SoldOutReason.NO_INVENTORY, java.time.Instant.EPOCH)));
        metrics.priceCheck(new StayDetailService.PriceCheckOutcome.Checked(
                new PriceCheckResult.Unavailable(PriceCheckResult.Reason.SUPPLIER_FAILURE)));
        metrics.priceCheck(new StayDetailService.PriceCheckOutcome.Checked(
                new PriceCheckResult.Unavailable(PriceCheckResult.Reason.BUDGET_EXHAUSTED)));
        metrics.priceCheck(new StayDetailService.PriceCheckOutcome.Checked(new PriceCheckResult.InvalidSelection()));
        metrics.priceCheck(new StayDetailService.PriceCheckOutcome.NotFound());
        metrics.priceCheck(new StayDetailService.PriceCheckOutcome.StayUnavailable());
        metrics.priceCheck(new StayDetailService.PriceCheckOutcome.PastCheckIn());

        assertThat(priceCheck("SOLD_OUT")).isEqualTo(1);
        assertThat(priceCheck("PRICE_CHECK_UNAVAILABLE")).isEqualTo(2);
        assertThat(priceCheck("INVALID_SELECTION")).isEqualTo(1);
        assertThat(priceCheck("STAY_NOT_FOUND")).isEqualTo(1);
        assertThat(priceCheck("STAY_DATA_UNAVAILABLE")).isEqualTo(1);
        assertThat(priceCheck("PAST_CHECK_IN")).isEqualTo(1);
        assertThat(priceCheck("CONFIRMED")).isZero();
        assertThat(tagKeys(ApiOutcomeMetrics.PRICE_CHECK)).containsExactly("result");
    }

    private double detail(String result, String offers, String reviews) {
        Counter counter = registry.find(ApiOutcomeMetrics.DETAIL)
                .tags("result", result, "offers", offers, "reviews", reviews).counter();
        return counter == null ? 0 : counter.count();
    }

    private double priceCheck(String result) {
        Counter counter = registry.find(ApiOutcomeMetrics.PRICE_CHECK).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private Set<String> tagKeys(String name) {
        return registry.find(name).meters().stream().map(Meter::getId)
                .flatMap(id -> id.getTags().stream()).map(io.micrometer.core.instrument.Tag::getKey)
                .collect(Collectors.toSet());
    }
}
