package org.alim.product.catalogue.api;

import java.math.BigDecimal;
import java.util.UUID;

import org.alim.product.catalogue.application.ProductPrice;
import org.alim.product.catalogue.application.ProductResult;
import org.alim.product.catalogue.application.ProductState;

import io.swagger.v3.oas.annotations.media.Schema;

public record ProductResponse(

        UUID id,

        @Schema(example = "MUG-001")
        String sku,

        @Schema(example = "Coffee mug")
        String name,

        @Schema(types = {"string", "null"})
        String description,

        @Schema(description = "null only on drafts that don't have a price yet")
        Price price,

        ProductState status,

        @Schema(description = "Whether customers can buy it now (status ACTIVE).")
        boolean sellable
) {

    @Schema(name = "PriceResponse")
    public record Price(

            @Schema(description = "With the currency's number of decimal places", example = "19.99")
            BigDecimal amount,

            @Schema(example = "EUR")
            String currency
    ) {

        static Price of(ProductPrice price) {
            return price == null ? null : new Price(price.amount(), price.currency());
        }
    }

    static ProductResponse of(ProductResult result) {
        return new ProductResponse(
                result.id(),
                result.sku(),
                result.name(),
                result.description(),
                Price.of(result.price()),
                result.status(),
                result.sellable()
        );
    }
}
