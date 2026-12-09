/**
 * Application layer: use cases. Transaction boundary, orchestration of domain objects, commands and queries.
 * <ul>
 *   <li>{@code @Service} classes, {@code @Transactional} (read-only by default).</li>
 *   <li>Depends on its own feature's {@code domain}. Talks to another feature only through that feature's {@code application} services, never its domain or repositories.</li>
 *   <li>Returns application results (records), never entities, to the API layer.</li>
 * </ul>
 */
package org.alim.product.catalogue.application;
