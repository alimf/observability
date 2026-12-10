package org.alim.product.catalogue.domain;

import java.util.Optional;

import org.alim.product.shared.domain.Sku;

/**
 * Port for storing and loading {@link Product} aggregates. Implemented in {@code catalogue.infrastructure}; the domain
 * doesn't know how products are persisted.
 * <p>
 * Implementations must:
 * <ul>
 *   <li>rebuild aggregates with {@link Product#restore}, so stored data is checked against the same invariants;</li>
 *   <li>enforce SKU uniqueness across all products, archived ones included, and translate a violation into
 *       {@link DuplicateSkuException} (a database unique constraint is the final guard against races);</li>
 *   <li>use optimistic locking, so concurrent changes to the same product can't overwrite each other.</li>
 * </ul>
 */
public interface ProductRepository {

    Optional<Product> findById(ProductId id);

    Optional<Product> findBySku(Sku sku);

    boolean existsBySku(Sku sku);

    /**
     * One page of products ordered by name, then id (a stable order for paging).
     *
     * @param status only products in this status, or all products when {@code null}
     * @param page   zero-based page number
     * @param size   page size, at least 1
     */
    ProductPage findPage(ProductStatus status, int page, int size);

    /**
     * Inserts a new product or updates an existing one.
     *
     * @throws DuplicateSkuException if another product already uses the product's SKU
     */
    void save(Product product);

    default Product getById(ProductId id) {
        return findById(id).orElseThrow(() -> new ProductNotFoundException(id));
    }
}
