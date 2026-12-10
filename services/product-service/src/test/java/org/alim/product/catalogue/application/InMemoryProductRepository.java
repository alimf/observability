package org.alim.product.catalogue.application;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.alim.product.catalogue.domain.DuplicateSkuException;
import org.alim.product.catalogue.domain.Product;
import org.alim.product.catalogue.domain.ProductId;
import org.alim.product.catalogue.domain.ProductPage;
import org.alim.product.catalogue.domain.ProductRepository;
import org.alim.product.catalogue.domain.ProductStatus;
import org.alim.product.shared.domain.Sku;

/**
 * Test double for the {@link ProductRepository} port with the contract's observable rules: unique SKUs, and loads
 * that return a copy (rebuilt with {@link Product#restore}), so a change is only stored when {@link #save} is called.
 */
class InMemoryProductRepository implements ProductRepository {

    private final Map<ProductId, Product> products = new LinkedHashMap<>();

    @Override
    public Optional<Product> findById(ProductId id) {
        return Optional.ofNullable(products.get(id)).map(InMemoryProductRepository::copy);
    }

    @Override
    public Optional<Product> findBySku(Sku sku) {
        return products.values().stream().filter(product -> product.sku().equals(sku)).findFirst()
                .map(InMemoryProductRepository::copy);
    }

    @Override
    public boolean existsBySku(Sku sku) {
        return findBySku(sku).isPresent();
    }

    @Override
    public ProductPage findPage(ProductStatus status, int page, int size) {

        List<Product> matching = products.values().stream()
                .filter(product -> status == null || product.status() == status)
                .sorted(Comparator.comparing(Product::name).thenComparing(product -> product.id().value()))
                .toList();

        List<Product> content = matching.stream().skip((long) page * size).limit(size)
                .map(InMemoryProductRepository::copy).toList();

        return new ProductPage(content, page, size, matching.size());
    }

    @Override
    public void save(Product product) {

        boolean skuTaken = products.values().stream()
                .anyMatch(other -> other.sku().equals(product.sku()) && !other.id().equals(product.id()));

        if (skuTaken) {
            throw new DuplicateSkuException(product.sku());
        }

        products.put(product.id(), copy(product));
    }

    private static Product copy(Product product) {
        return Product.restore(
                product.id(),
                product.sku(),
                product.name(),
                product.description().orElse(null),
                product.price().orElse(null),
                product.status()
        );
    }
}
