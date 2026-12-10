package org.alim.product.catalogue.api;

import org.alim.product.catalogue.application.CreateProductCommand;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Validates presence and size; the SKU format and the other business rules are checked by the domain.
 */
public record CreateProductRequest(

        @Schema(description = "Stock-keeping unit: 3-64 letters and digits in groups separated by single hyphens or "
                + "underscores. Stored in upper case. Can never change or be reused.", example = "MUG-001")
        @NotBlank(message = "sku is required")
        @Size(max = 64, message = "sku must be at most 64 characters")
        String sku,

        @Schema(example = "Coffee mug")
        @NotBlank(message = "name is required")
        @Size(max = 200, message = "name must be at most 200 characters")
        String name,

        @Schema(description = "Optional. Line breaks and tabs are allowed.", example = "A white ceramic mug, 330 ml")
        @Size(max = 4000, message = "description must be at most 4000 characters")
        String description,

        @Schema(description = "Optional while the product is a draft; required before it can be activated.")
        @Valid
        PriceRequest price
) {

    CreateProductCommand toCommand() {
        return new CreateProductCommand(sku, name, description, price == null ? null : price.toPrice());
    }
}
