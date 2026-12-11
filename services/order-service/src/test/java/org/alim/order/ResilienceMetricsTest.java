package org.alim.order;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;

import org.alim.order.service.PaymentClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Resilience4j meters that the runtime dashboard, recording rules and alerts read count exactly what the
 * payment path did (docs/instrumentation-strategy.md 13). Every attempt fails, with production's breaker and retry
 * settings (the retry wait shortened), so the counts are deterministic.
 */
@SpringBootTest(properties = {
        "app.payment.failure-rate=1.0",
        "resilience4j.circuitbreaker.instances.paymentClient.sliding-window-size=20",
        "resilience4j.circuitbreaker.instances.paymentClient.minimum-number-of-calls=10",
        "resilience4j.circuitbreaker.instances.paymentClient.failure-rate-threshold=50",
        "resilience4j.circuitbreaker.instances.paymentClient.wait-duration-in-open-state=10s",
        "resilience4j.retry.instances.paymentClient.max-attempts=3",
        "resilience4j.retry.instances.paymentClient.wait-duration=1ms"
})
class ResilienceMetricsTest {

    @Autowired
    private PaymentClient paymentClient;

    @Autowired
    private CircuitBreakerRegistry circuitBreakers;

    @Autowired
    private MeterRegistry registry;

    private double count(String name, String kind) {

        var meter = registry.find(name).tag("name", "paymentClient").tag("kind", kind);
        var timer = meter.timer();
        if (timer != null) {
            return timer.count();
        }
        // Resilience4j registers some counts as FunctionCounters (retry calls), others as Counters.
        var counter = meter.counter();
        if (counter != null) {
            return counter.count();
        }
        var functionCounter = meter.functionCounter();
        return functionCounter == null ? 0 : functionCounter.count();
    }

    @Test
    void metersCountRetriesFailuresAndRejectionsExactly() {

        // 4 payments x 3 attempts. The breaker opens after the 10th failed attempt (minimum 10 calls, 100% > 50%),
        // so the 4th payment's last two attempts are rejected without calling the provider.
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> paymentClient.authorize(UUID.randomUUID(), BigDecimal.TEN))
                    .isInstanceOf(RuntimeException.class);
        }

        assertThat(circuitBreakers.circuitBreaker("paymentClient").getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(count("resilience4j.circuitbreaker.calls", "failed")).isEqualTo(10);
        assertThat(count("resilience4j.circuitbreaker.calls", "successful")).isZero();
        assertThat(count("resilience4j.circuitbreaker.not.permitted.calls", "not_permitted")).isEqualTo(2);
        assertThat(count("resilience4j.retry.calls", "failed_with_retry")).isEqualTo(4);
        assertThat(count("resilience4j.retry.calls", "successful_without_retry")).isZero();
        assertThat(registry.get("resilience4j.circuitbreaker.failure.rate").tag("name", "paymentClient").gauge().value())
                .isEqualTo(100.0);
    }
}
