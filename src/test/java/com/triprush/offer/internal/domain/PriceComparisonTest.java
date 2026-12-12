package com.triprush.offer.internal.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.triprush.offer.Money;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** PROJECT_PLAN 5.2: 같은 통화의 총액만 compareTo로 비교하고 반올림·환전하지 않는다. */
@Tag("critical")
class PriceComparisonTest {

    private static Money krw(String amount) {
        return Money.parse(amount, "KRW", Money.BASIS);
    }

    @Test
    void sameValueWithDifferentScaleIsConfirmed() {
        assertThat(PriceComparison.compare(krw("240000"), krw("240000.00"))).isEqualTo(PriceComparison.Outcome.SAME);
    }

    @Test
    void detectsIncreaseAndDecrease() {
        assertThat(PriceComparison.compare(krw("240000"), krw("255000"))).isEqualTo(PriceComparison.Outcome.INCREASED);
        assertThat(PriceComparison.compare(krw("240000"), krw("239999"))).isEqualTo(PriceComparison.Outcome.DECREASED);
    }

    @Test
    void differentCurrencyStopsComparison() {
        Money usd = Money.parse("240000.00", "USD", Money.BASIS);
        assertThat(PriceComparison.compare(krw("240000"), usd)).isEqualTo(PriceComparison.Outcome.CURRENCY_MISMATCH);
    }
}
