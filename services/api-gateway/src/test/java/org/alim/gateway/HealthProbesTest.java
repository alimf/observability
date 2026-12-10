package org.alim.gateway;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The probe groups of the <b>main</b> {@code application.yaml} (the test one shadows it, so they are copied in): the
 * gateway's health depends on the gateway only, never on the services it routes to.
 */
@SpringBootTest
class HealthProbesTest {

    @DynamicPropertySource
    static void mainProbeGroups(DynamicPropertyRegistry registry) throws IOException {

        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("application.yaml", new FileSystemResource("src/main/resources/application.yaml"))) {
            EnumerablePropertySource<?> properties = (EnumerablePropertySource<?>) source;
            for (String name : properties.getPropertyNames()) {
                if (name.startsWith("management.endpoint.health.group.")) {
                    registry.add(name, () -> String.valueOf(properties.getProperty(name)));
                }
            }
        }
    }

    @Autowired
    private HealthEndpointGroups groups;

    @Test
    void probesDependOnTheGatewayOnly() {

        assertThat(groups.get("liveness").isMember("livenessState")).isTrue();
        assertThat(groups.get("readiness").isMember("readinessState")).isTrue();
        assertThat(groups.get("readiness").isMember("livenessState")).isFalse();
        assertThat(groups.get("readiness").isMember("ping")).isFalse();
    }
}
