package org.alim.order;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;

import org.alim.order.service.OrderRepository;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Micrometer meters this service creates, and so what the OpenTelemetry agent's Micrometer bridge exports at
 * runtime (ADR-0009): only the allow-list from libs/common's {@code micrometer-meters.properties}, with its histogram
 * buckets. Anything else would duplicate an agent metric (HTTP, JVM, Hikari pool state) or collide with a custom OTel
 * meter ({@code resilience4j.circuitbreaker.state}, owned by {@code OrderMetrics}). A real port, so Tomcat's meters
 * exist.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MicrometerMetersTest {

    // Every meter name the allow-list can produce here (an entry also enables longer names, e.g. <timer>.active).
    // <timer>.histogram are the test registry's (SimpleMeterRegistry) bucket gauges; the bridge exports buckets as
    // part of the OTel histogram instead.
    private static final Set<String> ALLOWED = Set.of(
            "logback.events",
            "hikaricp.connections.timeout",
            "resilience4j.circuitbreaker.calls",
            "resilience4j.circuitbreaker.calls.histogram",
            "resilience4j.circuitbreaker.not.permitted.calls",
            "resilience4j.circuitbreaker.failure.rate",
            "resilience4j.retry.calls",
            "tasks.scheduled.execution",
            "tasks.scheduled.execution.histogram",
            "tasks.scheduled.execution.active",
            "spring.data.repository.invocations",
            "spring.data.repository.invocations.histogram",
            "gen_ai.client.operation",
            "gen_ai.client.operation.histogram",
            "gen_ai.client.operation.active",
            "gen_ai.client.token.usage",
            "tomcat.threads.busy",
            "tomcat.threads.current",
            "tomcat.threads.config.max",
            "tomcat.connections.current",
            "tomcat.connections.keepalive.current",
            "tomcat.connections.config.max");

    // UUIDs (user, order, request ids), e-mail addresses, long numbers and hex ids (trace/span ids).
    private static final Pattern IDENTIFIER =
            Pattern.compile("(?i).*([0-9a-f]{8}-[0-9a-f]{4}-|@|\\d{6,}|\\b[0-9a-f]{16,}\\b).*");

    @Autowired
    private MeterRegistry registry;

    @Autowired
    private CircuitBreakerRegistry circuitBreakers;

    @Autowired
    private RetryRegistry retries;

    @Autowired
    private OrderRepository orders;

    private Set<String> meterNames() {

        // Meters that appear on first use: the paymentClient instances and the first repository call.
        circuitBreakers.circuitBreaker("paymentClient");
        retries.retry("paymentClient");
        orders.findByIdAndCustomerId(UUID.randomUUID(), UUID.randomUUID());

        Set<String> names = new TreeSet<>();
        for (Meter meter : registry.getMeters()) {
            names.add(meter.getId().getName());
        }
        return names;
    }

    private static List<Duration> buckets(Timer timer) {

        return Arrays.stream(timer.takeSnapshot().histogramCounts())
                .map(bucket -> Duration.ofNanos((long) bucket.bucket()))
                .toList();
    }

    /**
     * Registers a timer under {@code name} the way a library would, reads its buckets, and removes it again. For
     * meters this test can't trigger (model calls, the hourly cleanup).
     */
    private List<Duration> bucketsOfProbe(String name) {

        Timer probe = Timer.builder(name).tag("probe", "true").register(registry);
        try {
            return buckets(probe);
        } finally {
            registry.remove(probe);
        }
    }

    private static List<Duration> millis(long... values) {

        return Arrays.stream(values).mapToObj(Duration::ofMillis).toList();
    }

    @Test
    void onlyAllowListedMetersAreCreated() {

        assertThat(meterNames()).isSubsetOf(ALLOWED);
    }

    @Test
    void complementaryMetersExistForThisService() {

        assertThat(meterNames()).contains(
                "logback.events",
                "hikaricp.connections.timeout",
                "resilience4j.circuitbreaker.calls",
                "resilience4j.circuitbreaker.not.permitted.calls",
                "resilience4j.circuitbreaker.failure.rate",
                "resilience4j.retry.calls",
                "spring.data.repository.invocations",
                "tomcat.threads.busy",
                "tomcat.threads.config.max",
                "tomcat.connections.current");
    }

    @Test
    void metersOwnedElsewhereAreNotCreated() {

        meterNames();

        // OrderMetrics' gauge has the same name and labels; the agent measures HTTP, JVM, the pool and executors stay off.
        assertThat(registry.find("resilience4j.circuitbreaker.state").meters()).isEmpty();
        assertThat(registry.find("http.server.requests").meters()).isEmpty();
        assertThat(registry.find("jvm.memory.used").meters()).isEmpty();
        assertThat(registry.find("hikaricp.connections.usage").meters()).isEmpty();
        assertThat(registry.find("executor.completed").meters()).isEmpty();
        assertThat(registry.find("tomcat.global.request").meters()).isEmpty();
    }

    @Test
    void timersHaveExplicitBuckets() {

        meterNames();

        assertThat(buckets(registry.get("spring.data.repository.invocations").timer()))
                .isEqualTo(millis(2, 5, 10, 25, 50, 100, 250, 500, 1000));
        assertThat(bucketsOfProbe("resilience4j.circuitbreaker.calls"))
                .isEqualTo(millis(25, 50, 100, 150, 250, 500, 1000, 2500, 5000));
        assertThat(bucketsOfProbe("tasks.scheduled.execution"))
                .isEqualTo(millis(10, 100, 1000, 10_000, 60_000));
        assertThat(bucketsOfProbe("gen_ai.client.operation"))
                .isEqualTo(millis(500, 1000, 2000, 5000, 10_000, 20_000, 30_000, 60_000));
    }

    @Test
    void noTagCarriesAnIdentifier() {

        // The repository was just called with random UUIDs: arguments must never become tag values.
        meterNames();

        for (Meter meter : registry.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                assertThat(tag.getValue())
                        .as("%s{%s}", meter.getId().getName(), tag.getKey())
                        .doesNotMatch(IDENTIFIER);
            }
        }
    }
}
