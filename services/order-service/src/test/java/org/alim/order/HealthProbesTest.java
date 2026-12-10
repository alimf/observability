package org.alim.order;

import java.io.IOException;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.willReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The probe groups of the <b>main</b> {@code application.yaml} (the test one shadows it, so they are copied in):
 * liveness depends on the process only, readiness also on the service's own database.
 */
@SpringBootTest
@AutoConfigureMockMvc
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

    @Autowired
    private MockMvc mockMvc;

    // The real DataSource check (declared as a HealthContributor; one DataSource makes it a HealthIndicator), wrapped
    // so a test can report the database as down without stopping it.
    @MockitoSpyBean(name = "dbHealthContributor")
    private HealthContributor database;

    private void databaseReports(Health health) {

        HealthIndicator indicator = (HealthIndicator) database;
        willReturn(health).given(indicator).health(true);
        willReturn(health).given(indicator).health(false);
    }

    @Test
    void livenessDependsOnTheProcessOnly() {

        assertThat(groups.get("liveness").isMember("livenessState")).isTrue();
        assertThat(groups.get("liveness").isMember("db")).isFalse();
    }

    @Test
    void readinessIncludesTheOwnDatabase() {

        assertThat(groups.get("readiness").isMember("readinessState")).isTrue();
        assertThat(groups.get("readiness").isMember("db")).isTrue();
    }

    @Test
    void openPaymentCircuitBreakerDoesNotMakeTheServiceUnready() {

        // A payment provider outage fails new payments, not the whole service (orders can still be read), and
        // taking every instance out of service wouldn't bring the provider back.
        assertThat(groups.get("readiness").isMember("circuitBreakers")).isFalse();
        assertThat(groups.get("liveness").isMember("circuitBreakers")).isFalse();
    }

    @Test
    void databaseOutageMakesTheServiceUnreadyButStillAlive() throws Exception {

        databaseReports(Health.down().build());

        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"));
        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void healthyDatabaseMakesTheServiceReady() throws Exception {

        databaseReports(Health.up().build());

        mockMvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }
}
