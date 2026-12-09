package org.alim.product.catalogue.domain;

/**
 * Product lifecycle.
 *
 * <pre>
 * DRAFT ──activate──► ACTIVE ──deactivate──► INACTIVE ──archive──► ARCHIVED
 *   │                   ▲                        │
 *   │                   └────────activate────────┘
 *   └──────────────────────archive──────────────────────────────► ARCHIVED
 * </pre>
 *
 * <ul>
 *   <li>{@code DRAFT}: being prepared, not sellable. May still lack a price.</li>
 *   <li>{@code ACTIVE}: sellable. Has a price.</li>
 *   <li>{@code INACTIVE}: temporarily not sellable (e.g. seasonal). Keeps its data and can be reactivated.</li>
 *   <li>{@code ARCHIVED}: permanently retired. Terminal and read-only, kept so old orders and SKUs stay
 *       resolvable. An active product must be deactivated before it can be archived.</li>
 * </ul>
 */
public enum ProductStatus {

    DRAFT,
    ACTIVE,
    INACTIVE,
    ARCHIVED;

    public boolean canTransitionTo(ProductStatus target) {

        return switch (this) {
            case DRAFT -> target == ACTIVE || target == ARCHIVED;
            case ACTIVE -> target == INACTIVE;
            case INACTIVE -> target == ACTIVE || target == ARCHIVED;
            case ARCHIVED -> false;
        };
    }

    /**
     * Whether customers can buy the product in this state.
     */
    public boolean isSellable() {
        return this == ACTIVE;
    }

    /**
     * Whether the product's attributes (name, description, price) can still change.
     */
    public boolean isModifiable() {
        return this != ARCHIVED;
    }

    /**
     * Whether the product must have a price in this state: from its first activation on, it always has one.
     */
    public boolean requiresPrice() {
        return this == ACTIVE || this == INACTIVE;
    }
}
