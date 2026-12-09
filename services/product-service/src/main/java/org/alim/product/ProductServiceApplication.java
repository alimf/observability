package org.alim.product;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Catalogue & Pricing service: products, SKUs, categories and prices (docs/adr/0002). Security, error format and
 * request logging come from the common module's auto-configuration.
 */
@SpringBootApplication
public class ProductServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(ProductServiceApplication.class, args);
    }
}
