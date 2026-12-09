package org.alim.product.catalogue.domain;

import org.alim.product.shared.domain.DomainException;
import org.alim.product.shared.domain.Sku;

public class ProductNotFoundException extends DomainException {

    public ProductNotFoundException(ProductId productId) {
        super("PRODUCT_NOT_FOUND", "Product not found: " + productId);
    }

    public ProductNotFoundException(Sku sku) {
        super("PRODUCT_NOT_FOUND", "No product with SKU " + sku);
    }
}
