package com.triprush.offer;

import java.util.function.LongSupplier;

/** Public port: room rates and inventory for the detail API. remainingNanos is read at each start check. */
public interface OfferQuery {
    OfferResult find(long stayId, StayConditions conditions, LongSupplier remainingNanos);
}
