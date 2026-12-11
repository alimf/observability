package org.alim.order;

import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Micrometer meters this service creates, and so what the OpenTelemetry agent's Micrometer bridge exports at
 * runtime (ADR-0009): only the allow-list from libs/common's {@code micrometer-meters.properties}. Anything else
 * would duplicate an agent metric (HTTP, JVM, Hikari pool state) or collide with a custom OTel meter
 * ({@code resilience4j.circuitbreaker.state}, owned by {@code OrderMetrics}).
 */
@SpringBootTest
class MicrometerMetersTest {

    private static final Set<String> ALLOWED = Set.of(
            "logback.events",
            "hikaricp.connections.timeout",
            "resilience4j.circuitbreaker.calls",
            "resilience4j.circuitbreaker.not.permitted.calls",
            "resilience4j.retry.calls");

    @Autowired
    private MeterRegistry registry;

    @Autowired
    private CircuitBreakerRegistry circuitBreakers;

    @Autowired
    private RetryRegistry retries;

    private Set<String> meterNames() {

        // The paymentClient instances are created on first use; their meters are registered with them.
        circuitBreakers.circuitBreaker("paymentClient");
        retries.retry("paymentClient");

        Set<String> names = new TreeSet<>();
        for (Meter meter : registry.getMeters()) {
            names.add(meter.getId().getName());
        }
        return names;
    }

    @Test
    void exactlyTheAllowListedMetersAreCreated() {

        assertThat(meterNames()).containsExactlyInAnyOrderElementsOf(ALLOWED);
    }

    @Test
    void circuitBreakerStateGaugeIsLeftToTheCustomOpenTelemetryMeter() {

        assertThat(registry.find("resilience4j.circuitbreaker.state").meters()).isEmpty();
        assertThat(registry.find("http.server.requests").meters()).isEmpty();
        assertThat(registry.find("jvm.memory.used").meters()).isEmpty();
    }
}
