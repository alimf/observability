package org.alim.product.catalogue.domain;

import java.util.UUID;

/**
 * Identity of a {@link Product}. Internal to this service; other services refer to products by {@code Sku}
 * (docs/adr/0005).
 */
public record ProductId(UUID value) {

    public ProductId {
        if (value == null) {
            throw new InvalidProductException("id", "product id is required");
        }
    }

    public static ProductId newId() {
        return new ProductId(UUID.randomUUID());
    }

    public static ProductId of(UUID value) {
        return new ProductId(value);
    }

    public static ProductId of(String value) {

        if (value == null) {
            throw new InvalidProductException("id", "product id is required");
        }

        try {
            return new ProductId(UUID.fromString(value.strip()));
        } catch (IllegalArgumentException exception) {
            throw new InvalidProductException("id", "product id must be a UUID");
        }
    }

    @Override
    public String toString() {
        return value.toString();
    }
}
