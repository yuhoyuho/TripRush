package com.triprush.offer.internal.domain;

import com.triprush.offer.Money;

/** PROJECT_PLAN 5.2 comparison: same currency and basis only, BigDecimal.compareTo, no rounding or conversion. */
public final class PriceComparison {
    public enum Outcome { SAME, INCREASED, DECREASED, CURRENCY_MISMATCH }

    private PriceComparison() {
    }

    public static Outcome compare(Money displayed, Money current) {
        if (!displayed.currency().equals(current.currency()) || !displayed.basis().equals(current.basis())) {
            return Outcome.CURRENCY_MISMATCH;
        }
        int order = current.value().compareTo(displayed.value());
        return order == 0 ? Outcome.SAME : order > 0 ? Outcome.INCREASED : Outcome.DECREASED;
    }
}
