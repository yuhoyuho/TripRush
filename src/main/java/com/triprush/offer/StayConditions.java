package com.triprush.offer;

import java.time.LocalDate;
import java.util.Objects;

/** Same-condition key for supplier queries: stay dates [checkIn, checkOut) and guest count, validated by the caller. */
public record StayConditions(LocalDate checkIn, LocalDate checkOut, int guests) {
    public StayConditions {
        Objects.requireNonNull(checkIn);
        Objects.requireNonNull(checkOut);
        if (!checkOut.isAfter(checkIn) || guests < 1) {
            throw new IllegalArgumentException("conditions");
        }
    }
}
