package org.alim.product.catalogue.application;

import java.util.List;

import org.alim.product.catalogue.domain.ProductPage;

public record ProductPageResult(List<ProductResult> content, int page, int size, long totalElements, int totalPages) {

    static ProductPageResult of(ProductPage page) {
        return new ProductPageResult(
                page.products().stream().map(ProductResult::of).toList(),
                page.page(),
                page.size(),
                page.totalElements(),
                page.totalPages()
        );
    }
}
