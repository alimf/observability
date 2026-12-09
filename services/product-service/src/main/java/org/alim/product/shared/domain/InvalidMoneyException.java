package org.alim.product.shared.domain;

public class InvalidMoneyException extends DomainException {

    public InvalidMoneyException(String message) {
        super("INVALID_MONEY", message);
    }
}
