package org.alim.product;

import java.io.IOException;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The externalized settings in the <b>main</b> {@code application.yaml}: the host-run defaults stay as they were, and
 * the environment variables used for containers override them. The test {@code application.yaml} shadows the main
 * one in every Spring test, so this reads the file directly and resolves it against controlled variables only (not the
 * developer's real environment).
 */
class ApplicationConfigurationTest {

    private static MockEnvironment environment(String... variables) throws IOException {

        MockEnvironment environment = new MockEnvironment();
        for (int i = 0; i < variables.length; i += 2) {
            environment.setProperty(variables[i], variables[i + 1]);
        }

        // The mock's own variables come first, as environment variables do in a real application.
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("application.yaml", new FileSystemResource("src/main/resources/application.yaml"))) {
            environment.getPropertySources().addLast(source);
        }

        return environment;
    }

    @Test
    void hostDefaultsAreUnchanged() throws IOException {

        MockEnvironment environment = environment();

        assertThat(environment.getProperty("server.port")).isEqualTo("8083");
        assertThat(environment.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://localhost:5432/product_db?currentSchema=product_schema");
        assertThat(environment.getProperty("spring.datasource.username")).isEqualTo("product_service");
        assertThat(environment.getProperty("spring.datasource.password")).isEqualTo("product_service");
        assertThat(environment.getProperty("spring.security.oauth2.resourceserver.jwt.jwk-set-uri"))
                .isEqualTo("http://localhost:8081/.well-known/jwks.json");
    }

    @Test
    void databaseHostAndPortComeFromTheEnvironment() throws IOException {

        MockEnvironment environment = environment("DB_HOST", "postgres", "DB_PORT", "6543");

        assertThat(environment.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://postgres:6543/product_db?currentSchema=product_schema");
    }

    @Test
    void passwordFallsBackToTheComposeVariableAndDbPasswordWins() throws IOException {

        assertThat(environment("PRODUCT_DB_PASSWORD", "from-compose").getProperty("spring.datasource.password"))
                .isEqualTo("from-compose");
        assertThat(environment("PRODUCT_DB_PASSWORD", "from-compose", "DB_PASSWORD", "explicit")
                .getProperty("spring.datasource.password"))
                .isEqualTo("explicit");
    }

    @Test
    void portComesFromTheServiceSpecificVariable() throws IOException {

        assertThat(environment("PRODUCT_SERVICE_HTTP_PORT", "9083").getProperty("server.port")).isEqualTo("9083");
    }

    @Test
    void keySetLocationFollowsUserServicePortOrIsSetExplicitly() throws IOException {

        String property = "spring.security.oauth2.resourceserver.jwt.jwk-set-uri";

        assertThat(environment("USER_SERVICE_HTTP_PORT", "9081").getProperty(property))
                .isEqualTo("http://localhost:9081/.well-known/jwks.json");
        assertThat(environment("USER_SERVICE_JWKS_URI", "http://user-service:8081/.well-known/jwks.json")
                .getProperty(property))
                .isEqualTo("http://user-service:8081/.well-known/jwks.json");
    }

    @Test
    void databaseWaitAndShutdownDeadlineFitTheGatewayTimeout() throws IOException {

        // The gateway answers 504 after 10s (its response-timeout); Compose kills the container after 40s.
        assertThat(environment().getProperty("spring.datasource.hikari.connection-timeout", Long.class))
                .isLessThan(10_000);
        assertThat(DurationStyle.detectAndParse(
                environment().getRequiredProperty("spring.lifecycle.timeout-per-shutdown-phase")))
                .isBetween(Duration.ofSeconds(11), Duration.ofSeconds(25));
    }
}
