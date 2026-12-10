package org.alim.product.catalogue.application;

/**
 * Creates a product in {@code DRAFT}. {@code description} and {@code price} may be {@code null}; a price is needed
 * before the product can be activated.
 */
public record CreateProductCommand(String sku, String name, String description, ProductPrice price) {
}
