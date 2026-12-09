/**
 * Domain layer: aggregates, entities, value objects, domain exceptions and repository interfaces (ports).
 * <ul>
 *   <li>Business rules and invariants live here, on the aggregates.</li>
 *   <li>Depends on nothing else in this service except {@code org.alim.product.shared.domain}.</li>
 *   <li>Plain Java: no Spring, JPA/Hibernate, Jackson, HTTP or Lombok. Persistence mapping lives in {@code infrastructure}.</li>
 *   <li>Repository interfaces are declared here and implemented in {@code infrastructure}.</li>
 * </ul>
 */
package org.alim.product.catalogue.domain;
