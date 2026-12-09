package org.alim.product.shared.domain;

/**
 * A broken business rule. Every domain exception carries a stable, machine-readable {@link #code()} that the API
 * layer returns as the ProblemDetail {@code code}, and a message that is safe to show to clients.
 */
public abstract class DomainException extends RuntimeException {

    private final String code;

    protected DomainException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
