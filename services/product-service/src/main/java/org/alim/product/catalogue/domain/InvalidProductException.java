package org.alim.product.catalogue.domain;

import org.alim.product.shared.domain.DomainException;

/**
 * A product attribute violates its rules (missing, too long, malformed). {@link #field()} names the attribute.
 */
public class InvalidProductException extends DomainException {

    private final String field;

    public InvalidProductException(String field, String message) {
        super("INVALID_PRODUCT", message);
        this.field = field;
    }

    public String field() {
        return field;
    }
}
