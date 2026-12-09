package org.alim.product.catalogue.infrastructure;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.alim.product.catalogue.domain.Product;
import org.alim.product.catalogue.domain.ProductId;
import org.alim.product.catalogue.domain.ProductStatus;
import org.alim.product.shared.domain.Money;
import org.alim.product.shared.domain.Sku;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * Persistence model of {@link Product} (table {@code products}, migration {@code V1.001}). Only the repository
 * adapter uses it; the domain never sees it. Mapping is explicit in both directions: {@link #apply} copies the
 * aggregate's state in, {@link #toDomain} rebuilds the aggregate through {@link Product#restore}, so stored data is
 * re-checked against the domain invariants.
 */
@Entity
@Table(name = "products")
class ProductEntity {

    @Id
    private UUID id;

    @Column(nullable = false, updatable = false, length = 64)
    private String sku;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(length = 4000)
    private String description;

    @Column(name = "price_amount", precision = 19, scale = 4)
    private BigDecimal priceAmount;

    @Column(name = "price_currency", length = 3)
    private String priceCurrency;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ProductStatus status;

    // Null means "not persisted yet", which is how Spring Data tells an insert from an update for assigned ids.
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected ProductEntity() {
    }

    static ProductEntity newFor(Product product) {

        ProductEntity entity = new ProductEntity();
        entity.id = product.id().value();
        entity.sku = product.sku().value();
        entity.apply(product);

        return entity;
    }

    /**
     * Copies the aggregate's mutable state. Id and SKU are immutable and set only on creation.
     */
    void apply(Product product) {
        this.name = product.name();
        this.description = product.description().orElse(null);
        this.priceAmount = product.price().map(Money::amount).orElse(null);
        this.priceCurrency = product.price().map(price -> price.currency().getCurrencyCode()).orElse(null);
        this.status = product.status();
    }

    Product toDomain() {

        Money price = priceAmount == null ? null : Money.of(priceAmount, priceCurrency);

        return Product.restore(ProductId.of(id), Sku.of(sku), name, description, price, status);
    }

    // PostgreSQL stores microseconds; truncating here keeps the in-memory value equal to the stored one.
    @PrePersist
    void onCreate() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    UUID getId() {
        return id;
    }

    Long getVersion() {
        return version;
    }
}
