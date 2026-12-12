package com.triprush.offer;

import java.time.Instant;

/** Price re-check outcome (DOMAIN_RULES 가격 재확인 판단표 5~11). checkedAt is the UTC instant validation finished. */
public sealed interface PriceCheckResult {
    enum Direction { INCREASED, DECREASED }

    enum SoldOutReason { NO_INVENTORY, RATE_REMOVED }

    enum Reason { MAPPING_MISSING, BUDGET_EXHAUSTED, SUPPLIER_FAILURE, CURRENCY_MISMATCH }

    record Confirmed(Instant checkedAt, Money currentPrice) implements PriceCheckResult {
    }

    record PriceChanged(Direction direction, Instant checkedAt, Money currentPrice) implements PriceCheckResult {
    }

    record SoldOut(SoldOutReason reason, Instant checkedAt) implements PriceCheckResult {
    }

    record InvalidSelection() implements PriceCheckResult {
    }

    record Unavailable(Reason reason) implements PriceCheckResult {
    }
}
