package org.alim.product.catalogue.application;

import org.alim.product.catalogue.domain.ProductStatus;

/**
 * A product's lifecycle state as the application exposes it. Mirrors the domain's {@code ProductStatus}, so the API
 * layer doesn't depend on domain types; the transition rules stay in the domain.
 */
public enum ProductState {

    DRAFT,
    ACTIVE,
    INACTIVE,
    ARCHIVED;

    static ProductState of(ProductStatus status) {
        return valueOf(status.name());
    }

    ProductStatus toDomain() {
        return ProductStatus.valueOf(name());
    }
}
