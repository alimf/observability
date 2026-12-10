package org.alim.product.catalogue.api;

import org.alim.product.catalogue.application.ProductState;
import org.alim.product.catalogue.application.UpdateProductCommand;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

/**
 * Partial update (PATCH): omitted fields stay as they are. The lifecycle is driven by a target {@code status}, which
 * the domain validates; it is applied after the attribute changes.
 */
public record UpdateProductRequest(

        @Schema(example = "Coffee mug, large")
        @Size(max = 200, message = "name must be at most 200 characters")
        String name,

        @Schema(description = "An empty string removes the description.")
        @Size(max = 4000, message = "description must be at most 4000 characters")
        String description,

        @Valid
        PriceRequest price,

        @Schema(description = "Target lifecycle state: ACTIVE (activate, needs a price), INACTIVE (deactivate an "
                + "active product) or ARCHIVED (retire a draft or inactive product for good; read-only afterwards).")
        TargetStatus status
) {

    public enum TargetStatus {
        ACTIVE,
        INACTIVE,
        ARCHIVED
    }

    UpdateProductCommand toCommand() {
        return new UpdateProductCommand(
                name,
                description,
                price == null ? null : price.toPrice(),
                status == null ? null : ProductState.valueOf(status.name())
        );
    }
}
