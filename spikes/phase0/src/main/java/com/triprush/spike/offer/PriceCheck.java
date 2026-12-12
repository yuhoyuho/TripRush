package com.triprush.spike.offer;

import java.time.LocalDate;
import java.util.function.LongSupplier;

/** Public inbound port. The remaining budget is read through a standard Java contract, not a detail type. */
public interface PriceCheck {
    PriceCheckResult check(Selection selection, DisplayedPrice displayed, LongSupplier remainingNanos);

    record Selection(long stayId, String roomId, String rateId, LocalDate checkIn, LocalDate checkOut, int guests) {}

    record DisplayedPrice(String amount, String currency, String basis) {}

    enum PriceCheckResult { CONFIRMED, PRICE_CHANGED, SOLD_OUT, UNAVAILABLE }
}
