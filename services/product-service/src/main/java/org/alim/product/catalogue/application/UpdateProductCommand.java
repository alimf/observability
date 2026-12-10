package org.alim.product.catalogue.application;

/**
 * Partial update: a {@code null} field is left unchanged. An empty {@code description} removes it. Attribute changes
 * are applied before the {@code status} change, so a draft can get its price and be activated in one request. With
 * every field {@code null} it changes nothing.
 */
public record UpdateProductCommand(String name, String description, ProductPrice price, ProductState status) {
}
