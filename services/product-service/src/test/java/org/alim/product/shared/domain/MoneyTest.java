package org.alim.product.shared.domain;

import java.math.BigDecimal;
import java.util.Currency;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MoneyTest {

    @Test
    void storesAmountWithFourDecimalPlaces() {

        Money money = Money.of("19.99", "EUR");

        assertThat(money.amount()).isEqualByComparingTo("19.99");
        assertThat(money.amount().scale()).isEqualTo(Money.SCALE);
        assertThat(money.currency()).isEqualTo(Currency.getInstance("EUR"));
    }

    @Test
    void equalAmountsWithDifferentScalesAreEqual() {

        assertThat(Money.of("10.5", "EUR"))
                .isEqualTo(Money.of("10.5000", "EUR"))
                .isEqualTo(Money.of(new BigDecimal("10.50"), "EUR"))
                .hasSameHashCodeAs(Money.of("10.50", "EUR"));
    }

    @Test
    void differentCurrenciesAreNotEqual() {
        assertThat(Money.of("10", "EUR")).isNotEqualTo(Money.of("10", "USD"));
    }

    @Test
    void trailingZerosBeyondFourDecimalsAreNotLostPrecision() {
        assertThat(Money.of("1.500000", "EUR")).isEqualTo(Money.of("1.5", "EUR"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.00001", "1.23456", "-0.00001"})
    void rejectsMoreThanFourSignificantDecimals(String amount) {

        assertThatThrownBy(() -> Money.of(amount, "EUR"))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessage("amount must have at most 4 decimal places");
    }

    @Test
    void acceptsLargestAmountThatFitsStorage() {
        assertThat(Money.of("999999999999999.9999", "EUR").amount()).isEqualByComparingTo("999999999999999.9999");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1000000000000000", "1E+15", "-1000000000000000"})
    void rejectsAmountsWithMoreThanFifteenIntegerDigits(String amount) {

        assertThatThrownBy(() -> Money.of(amount, "EUR"))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessage("amount must have at most 15 integer digits");
    }

    @Test
    void zeroAndNegativeAmountsAreValidMoney() {

        assertThat(Money.of("0", "EUR").isPositive()).isFalse();
        assertThat(Money.of("-5", "EUR").isPositive()).isFalse();
        assertThat(Money.of("0.0001", "EUR").isPositive()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"19.99, 2", "20, 0", "20.10, 1", "0.0001, 4", "1E+3, 0"})
    void countsSignificantFractionDigits(String amount, int expected) {
        assertThat(Money.of(amount, "EUR").fractionDigits()).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void rejectsMissingCurrency(String currency) {

        assertThatThrownBy(() -> Money.of("1", currency))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessage("currency is required");
    }

    @ParameterizedTest
    @ValueSource(strings = {"EURO", "ABC", "eu", "€"})
    void rejectsUnknownCurrency(String currency) {

        assertThatThrownBy(() -> Money.of("1", currency))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessage("currency must be an ISO 4217 code");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "1,50", "", "1.2.3"})
    void rejectsNonNumericAmount(String amount) {

        assertThatThrownBy(() -> Money.of(amount, "EUR"))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessage("amount is not a number");
    }

    @Test
    void rejectsMissingAmount() {

        assertThatThrownBy(() -> Money.of((String) null, "EUR")).isInstanceOf(InvalidMoneyException.class);
        assertThatThrownBy(() -> new Money(null, Currency.getInstance("EUR")))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessage("amount is required");
        assertThatThrownBy(() -> new Money(BigDecimal.ONE, null))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessage("currency is required");
    }

    @Test
    void toStringShowsPlainAmountAndCurrency() {
        assertThat(Money.of("1E+3", "EUR")).hasToString("1000.0000 EUR");
    }

    @Test
    void exceptionCarriesStableCode() {

        assertThatThrownBy(() -> Money.of("x", "EUR"))
                .isInstanceOfSatisfying(InvalidMoneyException.class,
                        exception -> assertThat(exception.code()).isEqualTo("INVALID_MONEY"));
    }
}
