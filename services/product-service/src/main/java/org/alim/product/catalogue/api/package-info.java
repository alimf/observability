/**
 * API layer: REST controllers, request and response records, and the exception mapping for this feature.
 * <ul>
 *   <li>Thin controllers: validate input, call one application service, map the result to HTTP.</li>
 *   <li>Depends on its own feature's {@code application} layer only. Never on {@code infrastructure} or repositories.
 *       The exception advice is the one place that references domain exceptions, to map their codes.</li>
 *   <li>Errors are {@code ProblemDetail}s built with {@code org.alim.common.web.ProblemDetails}; advice classes are {@code @Order(0)}.</li>
 * </ul>
 */
package org.alim.product.catalogue.api;
