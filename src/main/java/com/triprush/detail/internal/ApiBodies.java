package com.triprush.detail.internal;

import com.triprush.catalog.StaySummary;
import com.triprush.offer.Money;
import com.triprush.offer.OfferItem;
import com.triprush.offer.OfferResult;
import com.triprush.offer.PriceCheckResult;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** Public JSON bodies of API_SPEC. Field order follows the 5.3 examples; amounts stay strings. */
final class ApiBodies {
    private ApiBodies() {
    }

    record Price(String amount, String currency, String basis) {
        static Price of(Money money) {
            return new Price(money.amount(), money.currency(), money.basis());
        }
    }

    record Stay(long id, String name, String description, String timeZone) {
    }

    record Item(String roomId, String rateId, Price price) {
    }

    record Offers(String status, List<Item> items) {
    }

    record ReviewsBody(String status, Long count, BigDecimal averageRating) {
    }

    record Detail(Stay stay, Offers offers, ReviewsBody reviews, boolean partial) {
    }

    record Error(String code) {
    }

    record InvalidRequest(String code, List<Violation> violations) {
    }

    record PriceCheckUnavailable(String status, String code) {
    }

    record Confirmed(String status, Instant checkedAt, Price currentPrice) {
    }

    record PriceChanged(String status, String direction, Instant checkedAt, Price currentPrice) {
    }

    record SoldOut(String status, String reason, Instant checkedAt) {
    }

    static Detail detail(StaySummary stay, OfferResult offers, StayDetailService.Reviews reviews) {
        Offers offersBody = switch (offers) {
            case OfferResult.Available available -> new Offers("AVAILABLE", available.items().stream()
                    .map(ApiBodies::item).toList());
            case OfferResult.SoldOut soldOut -> new Offers("SOLD_OUT", List.of());
            case OfferResult.Unknown unknown -> new Offers("UNKNOWN", List.of());
        };
        ReviewsBody reviewsBody = switch (reviews) {
            case StayDetailService.Reviews.Available available ->
                    new ReviewsBody("AVAILABLE", available.count(), available.averageRating());
            case StayDetailService.Reviews.Empty empty -> new ReviewsBody("EMPTY", 0L, null);
            case StayDetailService.Reviews.Unavailable unavailable -> new ReviewsBody("UNAVAILABLE", null, null);
        };
        boolean partial = offers instanceof OfferResult.Unknown || reviews instanceof StayDetailService.Reviews.Unavailable;
        return new Detail(new Stay(stay.id(), stay.name(), stay.description(), stay.timeZone().getId()),
                offersBody, reviewsBody, partial);
    }

    private static Item item(OfferItem item) {
        return new Item(item.roomId(), item.rateId(), Price.of(item.price()));
    }

    static Object priceCheck(PriceCheckResult result) {
        return switch (result) {
            case PriceCheckResult.Confirmed confirmed ->
                    new Confirmed("CONFIRMED", confirmed.checkedAt(), Price.of(confirmed.currentPrice()));
            case PriceCheckResult.PriceChanged changed -> new PriceChanged("PRICE_CHANGED", changed.direction().name(),
                    changed.checkedAt(), Price.of(changed.currentPrice()));
            case PriceCheckResult.SoldOut soldOut -> new SoldOut("SOLD_OUT", soldOut.reason().name(), soldOut.checkedAt());
            case PriceCheckResult.InvalidSelection invalid -> new Error("INVALID_SELECTION");
            case PriceCheckResult.Unavailable unavailable -> new PriceCheckUnavailable("UNAVAILABLE", "PRICE_CHECK_UNAVAILABLE");
        };
    }
}
