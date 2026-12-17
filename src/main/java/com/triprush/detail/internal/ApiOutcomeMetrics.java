package com.triprush.detail.internal;

import com.triprush.offer.OfferResult;
import com.triprush.offer.PriceCheckResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Application outcome counters of PROJECT_PLAN 9.4 (부분 응답률, 요금 상태 확인율, 가격 재확인 결과). Tags are finite
 * enums only; stay, room and request ids never become tags. Input errors rejected before the service (parse and
 * format errors) are not counted here: they are visible as http_server_requests{status="400"}.
 *
 * <ul>
 *   <li>{@code triprush.detail.responses{result, offers, reviews}}: result FOUND, NOT_FOUND, STAY_UNAVAILABLE,
 *       PAST_CHECK_IN; offers AVAILABLE, SOLD_OUT, UNKNOWN and reviews AVAILABLE, EMPTY, UNAVAILABLE for FOUND,
 *       NONE otherwise. partial = offers UNKNOWN or reviews UNAVAILABLE.</li>
 *   <li>{@code triprush.price.check.results{result}}: CONFIRMED, PRICE_CHANGED, SOLD_OUT, INVALID_SELECTION,
 *       PRICE_CHECK_UNAVAILABLE, STAY_NOT_FOUND, STAY_DATA_UNAVAILABLE, PAST_CHECK_IN.</li>
 * </ul>
 */
@Component
class ApiOutcomeMetrics {
    static final String DETAIL = "triprush.detail.responses";
    static final String PRICE_CHECK = "triprush.price.check.results";
    private static final String NONE = "NONE";

    private final MeterRegistry registry;

    ApiOutcomeMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    void detail(StayDetailService.DetailOutcome outcome) {
        switch (outcome) {
            case StayDetailService.DetailOutcome.Found found ->
                    detail("FOUND", offers(found.offers()), reviews(found.reviews()));
            case StayDetailService.DetailOutcome.NotFound notFound -> detail("NOT_FOUND", NONE, NONE);
            case StayDetailService.DetailOutcome.StayUnavailable unavailable -> detail("STAY_UNAVAILABLE", NONE, NONE);
            case StayDetailService.DetailOutcome.PastCheckIn past -> detail("PAST_CHECK_IN", NONE, NONE);
        }
    }

    void priceCheck(StayDetailService.PriceCheckOutcome outcome) {
        String result = switch (outcome) {
            case StayDetailService.PriceCheckOutcome.Checked checked -> switch (checked.result()) {
                case PriceCheckResult.Confirmed confirmed -> "CONFIRMED";
                case PriceCheckResult.PriceChanged changed -> "PRICE_CHANGED";
                case PriceCheckResult.SoldOut soldOut -> "SOLD_OUT";
                case PriceCheckResult.InvalidSelection invalid -> "INVALID_SELECTION";
                case PriceCheckResult.Unavailable unavailable -> "PRICE_CHECK_UNAVAILABLE";
            };
            case StayDetailService.PriceCheckOutcome.NotFound notFound -> "STAY_NOT_FOUND";
            case StayDetailService.PriceCheckOutcome.StayUnavailable unavailable -> "STAY_DATA_UNAVAILABLE";
            case StayDetailService.PriceCheckOutcome.PastCheckIn past -> "PAST_CHECK_IN";
        };
        Counter.builder(PRICE_CHECK).description("Price re-check outcomes by API result")
                .tag("result", result).register(registry).increment();
    }

    private void detail(String result, String offers, String reviews) {
        Counter.builder(DETAIL).description("Detail responses by result and optional-area state")
                .tag("result", result).tag("offers", offers).tag("reviews", reviews).register(registry).increment();
    }

    private static String offers(OfferResult offers) {
        return switch (offers) {
            case OfferResult.Available available -> "AVAILABLE";
            case OfferResult.SoldOut soldOut -> "SOLD_OUT";
            case OfferResult.Unknown unknown -> "UNKNOWN";
        };
    }

    private static String reviews(StayDetailService.Reviews reviews) {
        return switch (reviews) {
            case StayDetailService.Reviews.Available available -> "AVAILABLE";
            case StayDetailService.Reviews.Empty empty -> "EMPTY";
            case StayDetailService.Reviews.Unavailable unavailable -> "UNAVAILABLE";
        };
    }
}
