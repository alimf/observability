package org.alim.product.catalogue.application;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import org.alim.product.catalogue.domain.Product;
import org.alim.product.catalogue.domain.ProductId;
import org.alim.product.catalogue.domain.ProductNotFoundException;
import org.alim.product.catalogue.domain.ProductPage;
import org.alim.product.catalogue.domain.ProductRepository;
import org.alim.product.catalogue.domain.ProductStatus;
import org.alim.product.shared.domain.Sku;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Catalogue use cases. Each command loads, changes and saves one {@link Product} in one transaction; the aggregate
 * enforces every business rule, this class only orchestrates.
 * <p>
 * Two read models: the <b>catalogue</b> view ({@link #getSellable}, {@link #listSellable}) shows customers only
 * sellable ({@code ACTIVE}) products and answers {@code PRODUCT_NOT_FOUND} for all others, so drafts don't leak; the
 * <b>management</b> view ({@link #get}, {@link #list}) shows every product. Who may use which is decided by the
 * caller's role in the API layer.
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class ProductService {

    private final ProductRepository products;

    @Transactional
    public ProductResult create(CreateProductCommand command) {

        Product product = Product.create(
                ProductId.newId(),
                Sku.of(command.sku()),
                command.name(),
                command.description(),
                command.price() == null ? null : command.price().toMoney()
        );

        products.save(product);
        log.info("Product {} created with SKU {}", product.id(), product.sku());

        return ProductResult.of(product);
    }

    @Transactional
    public ProductResult update(UUID productId, UpdateProductCommand command) {

        Product product = products.getById(ProductId.of(productId));
        ProductStatus before = product.status();

        if (command.name() != null) {
            product.rename(command.name());
        }

        if (command.description() != null) {
            product.changeDescription(command.description());
        }

        if (command.price() != null) {
            product.changePrice(command.price().toMoney());
        }

        if (command.status() != null) {
            product.changeStatus(command.status().toDomain());
        }

        products.save(product);

        if (product.status() != before) {
            log.info("Product {} moved from {} to {}", product.id(), before, product.status());
        }

        return ProductResult.of(product);
    }

    public ProductResult get(UUID productId) {
        return ProductResult.of(products.getById(ProductId.of(productId)));
    }

    /**
     * @param status only products in this state, or all when {@code null}
     */
    public ProductPageResult list(ProductState status, int page, int size) {

        ProductPage result = products.findPage(status == null ? null : status.toDomain(), page, size);

        return ProductPageResult.of(result);
    }

    public ProductResult getSellable(UUID productId) {

        ProductId id = ProductId.of(productId);

        return products.findById(id)
                .filter(Product::isSellable)
                .map(ProductResult::of)
                .orElseThrow(() -> new ProductNotFoundException(id));
    }

    public ProductPageResult listSellable(int page, int size) {
        return ProductPageResult.of(products.findPage(ProductStatus.ACTIVE, page, size));
    }
}
