package org.alim.gateway;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Actuator settings of the <b>main</b> {@code application.yaml} (the test one shadows it, so they are copied in), with
 * the worst case on top: every endpoint exposed by mistake. The gateway has no authentication, so endpoints other than
 * health and info must not exist at all.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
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

    @Value("${local.server.port}")
    private int port;

    private int statusOf(String endpoint) throws Exception {

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("http://localhost:" + port + "/actuator/" + endpoint)).build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    @Test
    void onlyHealthAndInfoAnswerEvenWhenEverythingIsExposed() throws Exception {

        assertThat(statusOf("health")).isEqualTo(200);
        assertThat(statusOf("info")).isEqualTo(200);
        for (String endpoint : List.of("env", "configprops", "beans", "loggers", "heapdump", "threaddump", "mappings",
                "metrics", "gateway/routes")) {
            assertThat(statusOf(endpoint)).as(endpoint).isEqualTo(404);
        }
    }
}
