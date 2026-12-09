/**
 * Catalogue feature: products (aggregate {@code Product} with its {@code Sku}, current price and lifecycle).
 * <p>
 * Invariant: SKU codes are unique, immutable and never reused (docs/adr/0005).
 * <p>
 * Layers: {@code domain} ← {@code application} ← {@code api}; {@code infrastructure} implements domain ports.
 * See services/product-service/AGENTS.md for the dependency rules.
 */
package org.alim.product.catalogue;
