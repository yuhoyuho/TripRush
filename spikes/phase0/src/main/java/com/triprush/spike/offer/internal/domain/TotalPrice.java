package com.triprush.spike.offer.internal.domain;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Total stay price including tax and mandatory fees (PROJECT_PLAN 5.4). Pure Java, no framework types. */
public record TotalPrice(BigDecimal amount, String currency) {
    public static final String BASIS = "TOTAL_INCL_TAX_FEES";
    private static final Pattern AMOUNT = Pattern.compile("(0|[1-9][0-9]{0,11})(\\.[0-9]{1,6})?");
    private static final Map<String, Integer> SCALE = Map.of("KRW", 0, "USD", 2);

    public TotalPrice {
        Objects.requireNonNull(amount);
        Objects.requireNonNull(currency);
    }

    public static TotalPrice parse(String amount, String currency, String basis) {
        if (amount == null || amount.length() > 19 || !AMOUNT.matcher(amount).matches()) {
            throw new IllegalArgumentException("amount");
        }
        if (!SCALE.containsKey(currency) || !BASIS.equals(basis)) {
            throw new IllegalArgumentException("currency_or_basis");
        }
        BigDecimal value = new BigDecimal(amount);
        if (value.signum() <= 0 || value.stripTrailingZeros().scale() > SCALE.get(currency)) {
            throw new IllegalArgumentException("amount_scale");
        }
        return new TotalPrice(value, currency);
    }

    /** Negative, zero or positive; comparison stops when currencies differ. */
    public int compareSameCurrency(TotalPrice other) {
        if (!currency.equals(other.currency)) {
            throw new IllegalStateException("currency_mismatch");
        }
        return amount.compareTo(other.amount);
    }
}
