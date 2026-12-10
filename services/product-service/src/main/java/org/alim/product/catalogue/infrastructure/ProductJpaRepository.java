package org.alim.product.catalogue.infrastructure;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import org.alim.product.catalogue.domain.ProductStatus;

/**
 * Spring Data access to {@link ProductEntity}. Infrastructure-internal: everything else goes through
 * {@link JpaProductRepository}, which implements the domain port.
 */
interface ProductJpaRepository extends JpaRepository<ProductEntity, UUID> {

    Optional<ProductEntity> findBySku(String sku);

    boolean existsBySku(String sku);

    Page<ProductEntity> findByStatus(ProductStatus status, Pageable pageable);
}
