package org.alim.common.observability;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class MicrometerMeterDefaultsTest {

    private final MicrometerMeterDefaults defaults = new MicrometerMeterDefaults();

    @Test
    void disablesEveryMeterExceptTheAllowList() {

        StandardEnvironment environment = new StandardEnvironment();

        defaults.postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("management.metrics.enable.all")).isEqualTo("false");
        assertThat(environment.getProperty("management.metrics.enable.logback.events")).isEqualTo("true");
        assertThat(environment.getProperty("management.metrics.enable.resilience4j.circuitbreaker.state")).isNull();
    }

    @Test
    void applicationConfigurationOverridesTheDefaults() {

        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("applicationConfig",
                Map.of("management.metrics.enable.logback.events", "false")));

        defaults.postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("management.metrics.enable.logback.events")).isEqualTo("false");
        assertThat(environment.getPropertySources().stream().reduce((first, second) -> second).orElseThrow().getName())
                .isEqualTo(MicrometerMeterDefaults.PROPERTY_SOURCE_NAME);
    }
}
