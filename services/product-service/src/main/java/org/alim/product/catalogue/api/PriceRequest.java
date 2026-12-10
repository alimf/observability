package org.alim.product.catalogue.api;

import java.math.BigDecimal;

import org.alim.product.catalogue.application.ProductPrice;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

/**
 * Checks the shape only. Currency-specific rules (no more decimals than the currency uses, a real ISO 4217 code)
 * are the domain's and answer {@code 422}.
 */
@Schema(description = "A price. The amount may have no more decimal places than the currency uses (2 for EUR).")
public record PriceRequest(

        @Schema(example = "19.99")
        @NotNull(message = "amount is required")
        @Positive(message = "amount must be greater than zero")
        @Digits(integer = 15, fraction = 4, message = "amount must have at most 15 integer digits and 4 decimal places")
        BigDecimal amount,

        @Schema(description = "ISO 4217 currency code", example = "EUR")
        @NotBlank(message = "currency is required")
        @Pattern(regexp = "[A-Z]{3}", message = "currency must be a 3-letter ISO 4217 code in upper case")
        String currency
) {

    ProductPrice toPrice() {
        return new ProductPrice(amount, currency);
    }
}
