package org.alim.product.catalogue.domain;

import org.alim.product.shared.domain.DomainException;
import org.alim.product.shared.domain.Sku;

/**
 * Another product already uses this SKU. SKUs are never reused, not even those of archived products (docs/adr/0005).
 */
public class DuplicateSkuException extends DomainException {

    private final Sku sku;

    public DuplicateSkuException(Sku sku) {
        super("SKU_ALREADY_EXISTS", "SKU " + sku + " is already used by another product");
        this.sku = sku;
    }

    public Sku sku() {
        return sku;
    }
}
