package org.alim.product.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;

/**
 * Enables {@code @PreAuthorize}. The common JWT filter chain only separates public from authenticated paths; role
 * checks (admin-only catalogue changes) are declared on the controller methods. A denied call is a {@code 403
 * FORBIDDEN} ProblemDetail from the common advice.
 */
@Configuration
@EnableMethodSecurity
class MethodSecurityConfiguration {
}
