/**
 * Infrastructure layer: adapters that implement domain ports and talk to the outside world.
 * <ul>
 *   <li>Spring Data repositories implementing the domain repository interfaces, outbound clients, feature configuration.</li>
 *   <li>May depend on its own feature's {@code domain} and {@code application}. Nothing depends on {@code infrastructure} except Spring wiring.</li>
 * </ul>
 */
package org.alim.product.catalogue.infrastructure;
