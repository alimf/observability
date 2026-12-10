package org.alim.product;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The service starts with the platform conventions every service shares: open health probes, token-protected API,
 * RFC 9457 errors, request id propagation, and its own database schema created by Flyway.
 */
@SpringBootTest
@AutoConfigureMockMvc
class StartupTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private Flyway flyway;

    @Autowired
    private DataSource dataSource;

    @Test
    void healthIsUpWithoutToken() throws Exception {

        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void livenessAndReadinessProbesAreExposed() throws Exception {

        mockMvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }

    @Test
    void apiRequiresTokenByDefault() throws Exception {

        // Catalogue reads are public on purpose (app.security.public-paths); any other API path needs a token.
        mockMvc.perform(get("/api/v1/unknown"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void unknownPathForAuthenticatedUserIsProblemDetailNotFound() throws Exception {

        // The common error handling answers unmapped paths in the standard format.
        mockMvc.perform(get("/api/v1/unknown").with(jwt().jwt(token -> token.claim("roles", List.of("USER")))))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.timestamp").exists());
    }

    @Test
    void requestIdIsEchoedEvenWhenRequestIsRejected() throws Exception {

        // The logging filter runs before Spring Security (and skips /actuator/**), so use an API path.
        mockMvc.perform(get("/api/v1/unknown").header("X-Request-Id", "startup-test-1"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("X-Request-Id", "startup-test-1"));
    }

    @Test
    void flywayOwnsTheServiceSchema() throws Exception {

        assertThat(flyway.getConfiguration().getDefaultSchema()).isEqualTo("product_schema");

        List<String> schemas = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getSchemas()) {
            while (rows.next()) {
                schemas.add(rows.getString("TABLE_SCHEM").toLowerCase(Locale.ROOT));
            }
        }

        assertThat(schemas).contains("product_schema");
    }
}
