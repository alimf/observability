package org.alim.product.catalogue.application;

import java.math.BigDecimal;

import org.alim.product.shared.domain.Money;

/**
 * A price as plain values (amount, ISO 4217 currency code), going into commands and out of results.
 */
public record ProductPrice(BigDecimal amount, String currency) {

    Money toMoney() {
        return Money.of(amount, currency);
    }

    /**
     * Uses the currency's own number of decimal places ({@code 19.90} EUR, {@code 1500} JPY) instead of the storage
     * scale of 4. Exact: the domain guarantees a price never has more decimals than its currency.
     */
    static ProductPrice of(Money money) {
        int digits = money.currency().getDefaultFractionDigits();
        return new ProductPrice(money.amount().setScale(digits), money.currency().getCurrencyCode());
    }
}
