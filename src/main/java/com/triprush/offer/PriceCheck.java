package com.triprush.offer;

import java.util.function.LongSupplier;

/** Public port: re-check one selection against the supplier. The result is never cached. */
public interface PriceCheck {
    PriceCheckResult check(long stayId, StayConditions conditions, Selection selection, Money displayedPrice,
            LongSupplier remainingNanos);
}
