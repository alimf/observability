package org.alim.product.catalogue.infrastructure;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Spring Data access to {@link ProductEntity}. Infrastructure-internal: everything else goes through
 * {@link JpaProductRepository}, which implements the domain port.
 */
interface ProductJpaRepository extends JpaRepository<ProductEntity, UUID> {

    Optional<ProductEntity> findBySku(String sku);

    boolean existsBySku(String sku);
}
