package org.alim.product.shared.domain;

import java.math.BigDecimal;
import java.util.Currency;

/**
 * An amount in a currency. Immutable; equal when amount and currency are equal ({@code 10.5 EUR} equals
 * {@code 10.50 EUR}).
 * <p>
 * The amount is stored with exactly {@value #SCALE} decimal places, matching {@code NUMERIC(19,4)} storage. Values
 * with more significant decimal places are rejected, never rounded, so no money is silently lost. Money itself may be
 * zero or negative; rules such as "a price is positive" belong to the aggregate that uses it.
 */
public record Money(BigDecimal amount, Currency currency) {

    public static final int SCALE = 4;

    public static final int MAX_INTEGER_DIGITS = 15;

    public Money {

        if (amount == null) {
            throw new InvalidMoneyException("amount is required");
        }

        if (currency == null) {
            throw new InvalidMoneyException("currency is required");
        }

        BigDecimal significant = amount.stripTrailingZeros();

        if (significant.scale() > SCALE) {
            throw new InvalidMoneyException("amount must have at most " + SCALE + " decimal places");
        }

        if (significant.precision() - significant.scale() > MAX_INTEGER_DIGITS) {
            throw new InvalidMoneyException("amount must have at most " + MAX_INTEGER_DIGITS + " integer digits");
        }

        // Exact: the significant scale is at most SCALE, so no digits are dropped.
        amount = amount.setScale(SCALE);
    }

    public static Money of(BigDecimal amount, String currencyCode) {
        return new Money(amount, currency(currencyCode));
    }

    public static Money of(String amount, String currencyCode) {

        if (amount == null) {
            throw new InvalidMoneyException("amount is required");
        }

        try {
            return of(new BigDecimal(amount.strip()), currencyCode);
        } catch (NumberFormatException exception) {
            throw new InvalidMoneyException("amount is not a number");
        }
    }

    public boolean isPositive() {
        return amount.signum() > 0;
    }

    /**
     * Number of significant decimal places, e.g. 2 for {@code 19.9900}, 0 for {@code 20.0000}.
     */
    public int fractionDigits() {
        return Math.max(amount.stripTrailingZeros().scale(), 0);
    }

    @Override
    public String toString() {
        return amount.toPlainString() + " " + currency.getCurrencyCode();
    }

    private static Currency currency(String code) {

        if (code == null || code.isBlank()) {
            throw new InvalidMoneyException("currency is required");
        }

        try {
            return Currency.getInstance(code.strip());
        } catch (IllegalArgumentException exception) {
            throw new InvalidMoneyException("currency must be an ISO 4217 code");
        }
    }
}
