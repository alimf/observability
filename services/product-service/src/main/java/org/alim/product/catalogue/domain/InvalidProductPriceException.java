package org.alim.product.catalogue.domain;

import org.alim.product.shared.domain.DomainException;

/**
 * A price that a product can't have: not positive, more decimal places than its currency allows, or a currency that
 * isn't used for prices.
 */
public class InvalidProductPriceException extends DomainException {

    public InvalidProductPriceException(String message) {
        super("INVALID_PRODUCT_PRICE", message);
    }
}
