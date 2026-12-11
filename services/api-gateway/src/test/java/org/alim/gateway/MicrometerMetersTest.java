package org.alim.gateway;

import java.io.IOException;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Micrometer meters the gateway creates, and so what the OpenTelemetry agent's Micrometer bridge exports
 * (ADR-0009). The allow-list lives in the <b>main</b> {@code application.yaml} (the test one shadows it, so it is
 * copied in) and must equal libs/common's, which the gateway doesn't depend on.
 */
@SpringBootTest
class MicrometerMetersTest {

    // The allow-list and its histogram buckets; libs/common's file also holds servlet-only settings (Tomcat).
    private static final String PREFIX = "management.metrics.";

    private static Map<String, String> mainAllowList() throws IOException {

        Map<String, String> entries = new TreeMap<>();
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("application.yaml", new FileSystemResource("src/main/resources/application.yaml"))) {
            EnumerablePropertySource<?> properties = (EnumerablePropertySource<?>) source;
            for (String name : properties.getPropertyNames()) {
                // Bracketed YAML keys keep their dots: "management.metrics.enable[logback.events]".
                String key = name.replace("[", ".").replace("]", "");
                if (key.startsWith(PREFIX)) {
                    entries.put(key, String.valueOf(properties.getProperty(name)));
                }
            }
        }
        return entries;
    }

    @DynamicPropertySource
    static void mainMetricsConfiguration(DynamicPropertyRegistry registry) throws IOException {

        mainAllowList().forEach((name, value) -> registry.add(name, () -> value));
    }

    @Autowired
    private MeterRegistry registry;

    @Test
    void allowListMatchesTheServletServices() throws IOException {

        Properties common = PropertiesLoaderUtils.loadProperties(new FileSystemResource(
                "../../libs/common/src/main/resources/org/alim/common/observability/micrometer-meters.properties"));
        Map<String, String> commonEntries = new TreeMap<>();
        common.stringPropertyNames().stream()
                .filter(name -> name.startsWith(PREFIX))
                .forEach(name -> commonEntries.put(name, common.getProperty(name)));

        assertThat(mainAllowList()).isEqualTo(commonEntries);
    }

    @Test
    void onlyLogEventsAreCreated() {

        // The agent already measures HTTP server/client, gateway routes (http_route = route id) and the JVM.
        Set<String> names = new TreeSet<>();
        for (Meter meter : registry.getMeters()) {
            names.add(meter.getId().getName());
        }

        assertThat(names).containsExactly("logback.events");
    }
}
