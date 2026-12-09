/**
 * Shared value objects used by several features, for example {@code Sku} and {@code Money},
 * plus the {@code DomainException} base class.
 * <ul>
 *   <li>Immutable value objects and the exception base class only: no entities, repositories or services.</li>
 *   <li>Depends on nothing but the JDK.</li>
 * </ul>
 */
package org.alim.product.shared.domain;
