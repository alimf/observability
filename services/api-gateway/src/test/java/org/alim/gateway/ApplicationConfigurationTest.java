package org.alim.gateway;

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

    private static final String ROUTES = "spring.cloud.gateway.server.webflux.routes";

    @Test
    void hostDefaultsAreUnchanged() throws IOException {

        MockEnvironment environment = environment();

        assertThat(environment.getProperty("server.port")).isEqualTo("8080");
        assertThat(environment.getProperty(ROUTES + "[0].uri")).isEqualTo("http://localhost:8081");
        assertThat(environment.getProperty(ROUTES + "[1].uri")).isEqualTo("http://localhost:8082");
        assertThat(environment.getProperty(ROUTES + "[2].uri")).isEqualTo("http://localhost:8083");
    }

    @Test
    void backendsFollowTheServicePorts() throws IOException {

        MockEnvironment environment = environment(
                "USER_SERVICE_HTTP_PORT", "9081", "ORDER_SERVICE_HTTP_PORT", "9082", "PRODUCT_SERVICE_HTTP_PORT", "9083");

        assertThat(environment.getProperty(ROUTES + "[0].uri")).isEqualTo("http://localhost:9081");
        assertThat(environment.getProperty(ROUTES + "[1].uri")).isEqualTo("http://localhost:9082");
        assertThat(environment.getProperty(ROUTES + "[2].uri")).isEqualTo("http://localhost:9083");
    }

    @Test
    void explicitBackendUrlsWin() throws IOException {

        MockEnvironment environment = environment(
                "USER_SERVICE_URL", "http://user-service:8081",
                "ORDER_SERVICE_URL", "http://order-service:8082",
                "PRODUCT_SERVICE_URL", "http://product-service:8083",
                "USER_SERVICE_HTTP_PORT", "9081");

        assertThat(environment.getProperty(ROUTES + "[0].uri")).isEqualTo("http://user-service:8081");
        assertThat(environment.getProperty(ROUTES + "[1].uri")).isEqualTo("http://order-service:8082");
        assertThat(environment.getProperty(ROUTES + "[2].uri")).isEqualTo("http://product-service:8083");
    }

    @Test
    void portComesFromTheGatewayVariable() throws IOException {

        assertThat(environment("API_GATEWAY_HTTP_PORT", "9080").getProperty("server.port")).isEqualTo("9080");
    }

    @Test
    void shutdownDeadlineCoversTheLongestProxiedRequest() throws IOException {

        Duration responseTimeout = DurationStyle.detectAndParse(environment()
                .getRequiredProperty("spring.cloud.gateway.server.webflux.httpclient.response-timeout"));

        assertThat(DurationStyle.detectAndParse(
                environment().getRequiredProperty("spring.lifecycle.timeout-per-shutdown-phase")))
                .isBetween(responseTimeout.plusSeconds(1), Duration.ofSeconds(25));
    }
}
