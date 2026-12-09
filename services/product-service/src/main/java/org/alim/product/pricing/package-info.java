/**
 * Pricing feature: price history and scheduled prices (not built yet; the current price lives on {@code Product}).
 * <p>
 * Invariant: One price per SKU at any instant; amount greater than zero; explicit currency. Serves the internal price-quote API.
 * <p>
 * Layers: {@code domain} ← {@code application} ← {@code api}; {@code infrastructure} implements domain ports.
 * See services/product-service/AGENTS.md for the dependency rules.
 */
package org.alim.product.pricing;
