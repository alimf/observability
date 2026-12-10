package org.alim.product.catalogue.api;

import java.util.List;
import java.util.function.Function;

import org.alim.product.catalogue.application.ProductPageResult;
import org.alim.product.catalogue.application.ProductResult;

/**
 * Same shape as the other services' paged responses.
 */
public record PageResponse<T>(List<T> content, int page, int size, long totalElements, int totalPages) {

    static <T> PageResponse<T> of(ProductPageResult result, Function<ProductResult, T> mapper) {
        return new PageResponse<>(
                result.content().stream().map(mapper).toList(),
                result.page(),
                result.size(),
                result.totalElements(),
                result.totalPages()
        );
    }
}
