/**
 * Category feature: the category tree that products are grouped by (aggregate {@code Category}).
 * <p>
 * Invariant: No cycles in the hierarchy; slugs are unique. Products reference categories by id only.
 * <p>
 * Layers: {@code domain} ← {@code application} ← {@code api}; {@code infrastructure} implements domain ports.
 * See services/product-service/AGENTS.md for the dependency rules.
 */
package org.alim.product.category;
