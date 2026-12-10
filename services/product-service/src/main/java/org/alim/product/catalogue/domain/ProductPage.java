package org.alim.product.catalogue.domain;

import java.util.List;

/**
 * One page of a product query: the products on the page and the total number of matching products.
 */
public record ProductPage(List<Product> products, int page, int size, long totalElements) {

    public ProductPage {
        products = List.copyOf(products);
    }

    public int totalPages() {
        return size == 0 ? 0 : (int) Math.ceil((double) totalElements / size);
    }
}
