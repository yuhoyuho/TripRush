package com.triprush.offer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** DOMAIN_RULES 금액 표: 형식·자릿수·통화·포함 기준. 공개 입력 displayedPrice와 제휴사 응답이 같은 규칙을 쓴다. */
@Tag("critical")
class MoneyTest {

    @ParameterizedTest
    @CsvSource({"240000,KRW", "240000.00,KRW", "999999999999,KRW", "999999999999.99,USD", "1.5,USD", "0.01,USD",
            "999999999999.000000,KRW"})
    void acceptsAmountsWithinContract(String amount, String currency) {
        Money money = Money.parse(amount, currency, Money.BASIS);
        assertThat(money.amount()).isEqualTo(amount);
        assertThat(money.value()).isEqualByComparingTo(new BigDecimal(amount));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "0.00", "-1", "+1", "01", "1e5", " 1", "1 ", "", "240000.01", "1000000000000",
            "1.0000000", "1.", ".5", "１"})
    void rejectsKrwAmountsOutsideContract(String amount) {
        assertThat(Money.problems(amount, "KRW", Money.BASIS)).containsExactly(Money.Problem.INVALID_AMOUNT);
    }

    @Test
    void rejectsUsdBeyondTwoDecimalsAndOverlongText() {
        assertThat(Money.problems("1.001", "USD", Money.BASIS)).containsExactly(Money.Problem.INVALID_AMOUNT);
        // 20 chars: the 19-character cap applies even when the digits pattern matches.
        assertThat(Money.problems("999999999999.0000000", "USD", Money.BASIS)).contains(Money.Problem.INVALID_AMOUNT);
    }

    @Test
    void rejectsUnsupportedCurrencyAndBasisSeparately() {
        assertThat(Money.problems("100", "EUR", Money.BASIS)).containsExactly(Money.Problem.UNSUPPORTED_CURRENCY);
        assertThat(Money.problems("100", "krw", Money.BASIS)).containsExactly(Money.Problem.UNSUPPORTED_CURRENCY);
        assertThat(Money.problems("100", "KRW", "PER_NIGHT")).containsExactly(Money.Problem.UNSUPPORTED_BASIS);
        assertThat(Money.problems(null, null, null)).containsExactlyInAnyOrder(Money.Problem.INVALID_AMOUNT,
                Money.Problem.UNSUPPORTED_CURRENCY, Money.Problem.UNSUPPORTED_BASIS);
    }

    @Test
    void parseThrowsForAnyProblem() {
        assertThatThrownBy(() -> Money.parse("0", "KRW", Money.BASIS)).isInstanceOf(IllegalArgumentException.class);
    }
}
