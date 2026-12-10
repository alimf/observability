package org.alim.user;

import java.io.IOException;

import org.junit.jupiter.api.Test;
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

        assertThat(environment.getProperty("server.port")).isEqualTo("8081");
        assertThat(environment.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://localhost:5432/user_db?currentSchema=user_schema");
        assertThat(environment.getProperty("spring.datasource.username")).isEqualTo("user_service");
        assertThat(environment.getProperty("spring.datasource.password")).isEqualTo("user_service");
    }

    @Test
    void databaseHostAndPortComeFromTheEnvironment() throws IOException {

        MockEnvironment environment = environment("DB_HOST", "postgres", "DB_PORT", "6543");

        assertThat(environment.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://postgres:6543/user_db?currentSchema=user_schema");
    }

    @Test
    void passwordFallsBackToTheComposeVariableAndDbPasswordWins() throws IOException {

        assertThat(environment("USER_DB_PASSWORD", "from-compose").getProperty("spring.datasource.password"))
                .isEqualTo("from-compose");
        assertThat(environment("USER_DB_PASSWORD", "from-compose", "DB_PASSWORD", "explicit")
                .getProperty("spring.datasource.password"))
                .isEqualTo("explicit");
    }

    @Test
    void portComesFromTheServiceSpecificVariable() throws IOException {

        assertThat(environment("USER_SERVICE_HTTP_PORT", "9081").getProperty("server.port")).isEqualTo("9081");
    }
}
