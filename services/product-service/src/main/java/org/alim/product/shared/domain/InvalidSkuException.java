package org.alim.product.shared.domain;

public class InvalidSkuException extends DomainException {

    public InvalidSkuException(String message) {
        super("INVALID_SKU", message);
    }
}
