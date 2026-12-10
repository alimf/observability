package org.alim.product.catalogue.domain;

import java.util.Currency;
import java.util.Objects;
import java.util.Optional;

import org.alim.product.shared.domain.Money;
import org.alim.product.shared.domain.Sku;

/**
 * Aggregate root of the catalogue: a sellable product with its SKU and current price.
 * <p>
 * Invariants, checked on every change and when rebuilt from storage:
 * <ul>
 *   <li>The id and SKU never change. The SKU is never reused by another product.</li>
 *   <li>The name is 1 to {@value #NAME_MAX_LENGTH} characters after trimming, with no control characters.</li>
 *   <li>The description is optional, at most {@value #DESCRIPTION_MAX_LENGTH} characters; line breaks and tabs are
 *       the only control characters allowed. A blank description is stored as none.</li>
 *   <li>A price is positive, in a real currency, with no more decimal places than that currency uses (2 for EUR,
 *       0 for JPY).</li>
 *   <li>A draft may lack a price; {@code ACTIVE} and {@code INACTIVE} products always have one.</li>
 *   <li>Status changes follow {@link ProductStatus#canTransitionTo}. Archived products are read-only.</li>
 * </ul>
 * Equality is by identity ({@link ProductId}).
 */
public final class Product {

    public static final int NAME_MAX_LENGTH = 200;

    public static final int DESCRIPTION_MAX_LENGTH = 4000;

    private final ProductId id;

    private final Sku sku;

    private String name;

    private String description;

    private Money price;

    private ProductStatus status;

    private Product(ProductId id, Sku sku, String name, String description, Money price, ProductStatus status) {
        this.id = id;
        this.sku = sku;
        this.name = name;
        this.description = description;
        this.price = price;
        this.status = status;
    }

    /**
     * Creates a new product in {@code DRAFT}. The price may be {@code null} until the product is activated.
     */
    public static Product create(ProductId id, Sku sku, String name, String description, Money price) {

        return new Product(
                requireId(id),
                requireSku(sku),
                validName(name),
                validDescription(description),
                price == null ? null : validPrice(price),
                ProductStatus.DRAFT
        );
    }

    /**
     * Rebuilds a stored product. For repository implementations only: applies the same invariants as
     * {@link #create}, plus the status/price rule, so corrupt data fails loudly instead of spreading.
     */
    public static Product restore(
            ProductId id,
            Sku sku,
            String name,
            String description,
            Money price,
            ProductStatus status
    ) {

        if (status == null) {
            throw new InvalidProductException("status", "status is required");
        }

        Product product = new Product(
                requireId(id),
                requireSku(sku),
                validName(name),
                validDescription(description),
                price == null ? null : validPrice(price),
                status
        );

        if (status.requiresPrice() && price == null) {
            throw new InvalidProductPriceException("A " + status + " product must have a price");
        }

        return product;
    }

    public void rename(String newName) {
        requireModifiable("renamed");
        this.name = validName(newName);
    }

    public void changeDescription(String newDescription) {
        requireModifiable("changed");
        this.description = validDescription(newDescription);
    }

    public void changePrice(Money newPrice) {

        requireModifiable("repriced");

        if (newPrice == null) {
            throw new InvalidProductPriceException("price is required");
        }

        this.price = validPrice(newPrice);
    }

    /**
     * Makes the product sellable, from {@code DRAFT} (first launch) or {@code INACTIVE} (reactivation). Requires a
     * price.
     */
    public void activate() {

        requireTransition(ProductStatus.ACTIVE, "activated");

        if (price == null) {
            throw new ProductStateException(id, status, "activated without a price");
        }

        this.status = ProductStatus.ACTIVE;
    }

    /**
     * Temporarily stops selling an active product.
     */
    public void deactivate() {
        requireTransition(ProductStatus.INACTIVE, "deactivated");
        this.status = ProductStatus.INACTIVE;
    }

    /**
     * Permanently retires a draft or inactive product. Active products must be deactivated first.
     */
    public void archive() {
        requireTransition(ProductStatus.ARCHIVED, "archived");
        this.status = ProductStatus.ARCHIVED;
    }

    /**
     * Moves the product to {@code target} through the matching lifecycle operation ({@link #activate},
     * {@link #deactivate} or {@link #archive}), so a "target state" request obeys the same rules. Going back to
     * {@code DRAFT} is never allowed.
     */
    public void changeStatus(ProductStatus target) {

        if (target == null) {
            throw new InvalidProductException("status", "status is required");
        }

        switch (target) {
            case ACTIVE -> activate();
            case INACTIVE -> deactivate();
            case ARCHIVED -> archive();
            case DRAFT -> throw new ProductStateException(id, status, "moved back to DRAFT");
        }
    }

    public ProductId id() {
        return id;
    }

    public Sku sku() {
        return sku;
    }

    public String name() {
        return name;
    }

    public Optional<String> description() {
        return Optional.ofNullable(description);
    }

    public Optional<Money> price() {
        return Optional.ofNullable(price);
    }

    public ProductStatus status() {
        return status;
    }

    public boolean isSellable() {
        return status.isSellable();
    }

    private void requireModifiable(String action) {
        if (!status.isModifiable()) {
            throw new ProductStateException(id, status, action);
        }
    }

    private void requireTransition(ProductStatus target, String action) {
        if (!status.canTransitionTo(target)) {
            throw new ProductStateException(id, status, action);
        }
    }

    private static ProductId requireId(ProductId id) {
        if (id == null) {
            throw new InvalidProductException("id", "product id is required");
        }
        return id;
    }

    private static Sku requireSku(Sku sku) {
        if (sku == null) {
            throw new InvalidProductException("sku", "SKU is required");
        }
        return sku;
    }

    private static String validName(String name) {

        if (name == null || name.isBlank()) {
            throw new InvalidProductException("name", "name is required");
        }

        String trimmed = name.strip();

        if (trimmed.length() > NAME_MAX_LENGTH) {
            throw new InvalidProductException("name", "name must be at most " + NAME_MAX_LENGTH + " characters");
        }

        if (trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new InvalidProductException("name", "name must not contain control characters");
        }

        return trimmed;
    }

    private static String validDescription(String description) {

        if (description == null || description.isBlank()) {
            return null;
        }

        String trimmed = description.strip();

        if (trimmed.length() > DESCRIPTION_MAX_LENGTH) {
            throw new InvalidProductException(
                    "description", "description must be at most " + DESCRIPTION_MAX_LENGTH + " characters");
        }

        boolean forbiddenControl = trimmed.chars()
                .anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\r' && c != '\t');

        if (forbiddenControl) {
            throw new InvalidProductException(
                    "description", "description must not contain control characters other than line breaks and tabs");
        }

        return trimmed;
    }

    private static Money validPrice(Money price) {

        if (!price.isPositive()) {
            throw new InvalidProductPriceException("price must be greater than zero");
        }

        Currency currency = price.currency();
        int allowedDigits = currency.getDefaultFractionDigits();

        // Negative for pseudo-currencies such as XXX (no currency) or XAU (gold).
        if (allowedDigits < 0) {
            throw new InvalidProductPriceException(currency.getCurrencyCode() + " can't be used for prices");
        }

        if (price.fractionDigits() > allowedDigits) {
            throw new InvalidProductPriceException(
                    "price in " + currency.getCurrencyCode() + " must have at most " + allowedDigits + " decimal places");
        }

        return price;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || (other instanceof Product product && id.equals(product.id));
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }

    @Override
    public String toString() {
        return "Product[id=" + id + ", sku=" + sku + ", status=" + status + "]";
    }
}
