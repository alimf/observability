package org.alim.product;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The Actuator settings of the <b>main</b> {@code application.yaml} (the test one shadows it, so they are copied in), with
 * the worst case on top: every endpoint exposed by mistake. Only health and info may answer.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ActuatorExposureTest {

    @DynamicPropertySource
    static void mainActuatorSettings(DynamicPropertyRegistry registry) throws IOException {

        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("application.yaml", new FileSystemResource("src/main/resources/application.yaml"))) {
            EnumerablePropertySource<?> properties = (EnumerablePropertySource<?>) source;
            for (String name : properties.getPropertyNames()) {
                if (name.startsWith("management.endpoint") && !name.contains(".exposure.")) {
                    registry.add(name, () -> String.valueOf(properties.getProperty(name)));
                }
            }
        }
        registry.add("management.endpoints.web.exposure.include", () -> "*");
    }

    private static final List<String> SENSITIVE =
            List.of("env", "configprops", "beans", "loggers", "heapdump", "threaddump", "mappings", "metrics");

    @Autowired
    private MockMvc mockMvc;

    private static RequestPostProcessor caller(String role) {
        return jwt().authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    @Test
    void sensitiveEndpointsAreClosedToAnonymousCallersAndUsers() throws Exception {

        for (String endpoint : SENSITIVE) {
            mockMvc.perform(get("/actuator/" + endpoint)).andExpect(status().isUnauthorized());
            mockMvc.perform(get("/actuator/" + endpoint).with(caller("USER"))).andExpect(status().isForbidden());
        }
    }

    @Test
    void sensitiveEndpointsAreSwitchedOffEvenWhenExposed() throws Exception {

        // An admin passes the security chain, so 404 proves that the endpoint itself doesn't exist.
        for (String endpoint : SENSITIVE) {
            mockMvc.perform(get("/actuator/" + endpoint).with(caller("ADMIN"))).andExpect(status().isNotFound());
        }
    }

    @Test
    void healthDetailsAreForAdminsOnly() throws Exception {

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components").doesNotExist());
        mockMvc.perform(get("/actuator/health").with(caller("USER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components").doesNotExist());
        mockMvc.perform(get("/actuator/health").with(caller("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.components.db").exists());
    }
}
