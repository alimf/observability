package org.alim.product.catalogue.application;

import java.util.UUID;

import org.alim.product.catalogue.domain.Product;

/**
 * A product as returned by the use cases. {@code description} and {@code price} may be {@code null}.
 */
public record ProductResult(
        UUID id,
        String sku,
        String name,
        String description,
        ProductPrice price,
        ProductState status,
        boolean sellable
) {

    static ProductResult of(Product product) {
        return new ProductResult(
                product.id().value(),
                product.sku().value(),
                product.name(),
                product.description().orElse(null),
                product.price().map(ProductPrice::of).orElse(null),
                ProductState.of(product.status()),
                product.isSellable()
        );
    }
}
