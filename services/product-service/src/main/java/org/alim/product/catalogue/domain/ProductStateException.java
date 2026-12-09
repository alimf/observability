package org.alim.product.catalogue.domain;

import org.alim.product.shared.domain.DomainException;

/**
 * An operation isn't allowed in the product's current lifecycle state, e.g. activating an archived product or
 * changing the price of one.
 */
public class ProductStateException extends DomainException {

    private final ProductId productId;

    private final ProductStatus status;

    public ProductStateException(ProductId productId, ProductStatus status, String action) {
        super("PRODUCT_STATE_CONFLICT", "Product " + productId + " is " + status + " and can't be " + action);
        this.productId = productId;
        this.status = status;
    }

    public ProductId productId() {
        return productId;
    }

    public ProductStatus status() {
        return status;
    }
}
