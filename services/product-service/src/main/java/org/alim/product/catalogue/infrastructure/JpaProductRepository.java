package org.alim.product.catalogue.infrastructure;

import java.util.Locale;
import java.util.Optional;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import org.alim.product.catalogue.domain.DuplicateSkuException;
import org.alim.product.catalogue.domain.Product;
import org.alim.product.catalogue.domain.ProductId;
import org.alim.product.catalogue.domain.ProductPage;
import org.alim.product.catalogue.domain.ProductRepository;
import org.alim.product.catalogue.domain.ProductStatus;
import org.alim.product.shared.domain.Sku;

/**
 * PostgreSQL implementation of the {@link ProductRepository} port (JPA).
 * <p>
 * <b>Optimistic locking:</b> {@link #save} writes through the entity that {@link #findById} loaded in the same
 * transaction, so its {@code version} is the one the caller read. If another transaction changed the product in the
 * meantime, the {@code UPDATE ... WHERE version = ?} matches no row and {@code save} throws Spring's
 * {@link org.springframework.orm.ObjectOptimisticLockingFailureException}. Load and save a product within one
 * transaction (application services are {@code @Transactional}).
 * <p>
 * {@code save} flushes immediately, so constraint violations surface here and can be translated: a duplicate SKU
 * becomes {@link DuplicateSkuException}. The database's unique constraint is what makes this safe against races.
 */
@Repository
@Transactional(propagation = Propagation.MANDATORY)
class JpaProductRepository implements ProductRepository {

    static final String SKU_UNIQUE_CONSTRAINT = "uq_products_sku";

    // Matches the (status, name, id) browse index; id makes the order total, so pages never overlap.
    private static final Sort BROWSE_ORDER = Sort.by("name", "id");

    private final ProductJpaRepository jpa;

    JpaProductRepository(ProductJpaRepository jpa) {
        this.jpa = jpa;
    }

    @Override
    public Optional<Product> findById(ProductId id) {
        return jpa.findById(id.value()).map(ProductEntity::toDomain);
    }

    @Override
    public Optional<Product> findBySku(Sku sku) {
        return jpa.findBySku(sku.value()).map(ProductEntity::toDomain);
    }

    @Override
    public boolean existsBySku(Sku sku) {
        return jpa.existsBySku(sku.value());
    }

    @Override
    public ProductPage findPage(ProductStatus status, int page, int size) {

        PageRequest request = PageRequest.of(page, size, BROWSE_ORDER);
        Page<ProductEntity> entities = status == null ? jpa.findAll(request) : jpa.findByStatus(status, request);

        return new ProductPage(
                entities.getContent().stream().map(ProductEntity::toDomain).toList(),
                page,
                size,
                entities.getTotalElements()
        );
    }

    @Override
    public void save(Product product) {

        ProductEntity entity = jpa.findById(product.id().value())
                .map(existing -> {
                    existing.apply(product);
                    return existing;
                })
                .orElseGet(() -> ProductEntity.newFor(product));

        try {
            jpa.saveAndFlush(entity);
        } catch (DataIntegrityViolationException exception) {
            if (violates(exception, SKU_UNIQUE_CONSTRAINT)) {
                throw new DuplicateSkuException(product.sku());
            }
            throw exception;
        }
    }

    private static boolean violates(DataIntegrityViolationException exception, String constraint) {

        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof org.hibernate.exception.ConstraintViolationException violation
                    && violation.getConstraintName() != null
                    && violation.getConstraintName().toLowerCase(Locale.ROOT).contains(constraint)) {
                return true;
            }
        }

        // Fallback for drivers that don't report the constraint name separately.
        String message = exception.getMostSpecificCause().getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains(constraint);
    }
}
