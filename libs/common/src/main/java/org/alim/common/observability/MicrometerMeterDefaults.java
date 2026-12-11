package org.alim.common.observability;

import java.io.IOException;
import java.io.UncheckedIOException;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;

/**
 * Adds the Micrometer meter allow-list ({@code micrometer-meters.properties} next to this class) to every servlet
 * service, with the lowest precedence, so {@code application.yaml}, test properties and environment variables still
 * override each entry.
 * <p>
 * The OpenTelemetry agent's Micrometer bridge exports every meter Boot's registry creates. These
 * {@code management.metrics.enable.*} defaults make sure only the meters the agent doesn't already measure are
 * created at all (docs/instrumentation-strategy.md, ADR-0009). A property source rather than configuration in each
 * {@code application.yaml}, because the test {@code application.yaml} shadows the main one: this way tests see the
 * same meters as production.
 */
public class MicrometerMeterDefaults implements EnvironmentPostProcessor {

    static final String PROPERTY_SOURCE_NAME = "micrometerMeterDefaults";

    private static final String LOCATION = "org/alim/common/observability/micrometer-meters.properties";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {

        if (environment.getPropertySources().contains(PROPERTY_SOURCE_NAME)) {
            return;
        }

        try {
            environment.getPropertySources()
                    .addLast(new ResourcePropertySource(PROPERTY_SOURCE_NAME, new ClassPathResource(LOCATION)));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + LOCATION, e);
        }
    }
}
