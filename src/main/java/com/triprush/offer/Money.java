package com.triprush.offer;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Whole-stay total including tax and mandatory fees (PROJECT_PLAN 5.4, DOMAIN_RULES 금액). The original text is kept
 * so the public API returns the supplier string unchanged; comparisons use {@link #value()} only within one currency.
 */
public record Money(String amount, String currency, String basis) {
    public static final String BASIS = "TOTAL_INCL_TAX_FEES";
    private static final Pattern AMOUNT = Pattern.compile("(0|[1-9][0-9]{0,11})(\\.[0-9]{1,6})?");
    private static final Map<String, Integer> SCALE = Map.of("KRW", 0, "USD", 2);

    public enum Problem { INVALID_AMOUNT, UNSUPPORTED_CURRENCY, UNSUPPORTED_BASIS }

    public Money {
        if (!problems(amount, currency, basis).isEmpty()) {
            throw new IllegalArgumentException("money");
        }
    }

    public static Money parse(String amount, String currency, String basis) {
        return new Money(amount, currency, basis);
    }

    /** Every rule violated by the three fields; empty means valid. */
    public static Set<Problem> problems(String amount, String currency, String basis) {
        Set<Problem> problems = EnumSet.noneOf(Problem.class);
        Integer scale = currency == null ? null : SCALE.get(currency);
        if (scale == null) {
            problems.add(Problem.UNSUPPORTED_CURRENCY);
        }
        if (!BASIS.equals(basis)) {
            problems.add(Problem.UNSUPPORTED_BASIS);
        }
        if (amount == null || amount.length() > 19 || !AMOUNT.matcher(amount).matches()) {
            problems.add(Problem.INVALID_AMOUNT);
        } else {
            BigDecimal value = new BigDecimal(amount);
            if (value.signum() <= 0 || (scale != null && value.stripTrailingZeros().scale() > scale)) {
                problems.add(Problem.INVALID_AMOUNT);
            }
        }
        return problems;
    }

    public BigDecimal value() {
        return new BigDecimal(amount);
    }
}
