package org.alim.order.observability;

import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;

import java.util.List;

/**
 * Business metrics, recorded through the vendor-neutral OpenTelemetry metrics API.
 * <p>
 * A Prometheus-compatible backend sees them as {@code orders_created_total},
 * {@code orders_creation_failures_total}, {@code orders_payment_success_total},
 * {@code orders_creation_duration_seconds_*} and {@code resilience4j_circuitbreaker_state}.
 */
@Component
public class OrderMetrics {

  private static final AttributeKey<String> NAME = AttributeKey.stringKey("name");
  private static final AttributeKey<String> STATE = AttributeKey.stringKey("state");

  private final LongCounter ordersCreated;

  private final LongCounter orderCreationFailures;

  private final LongCounter paymentSuccess;

  private final DoubleHistogram orderCreationDuration;

  public OrderMetrics(OpenTelemetry openTelemetry, CircuitBreakerRegistry circuitBreakers) {

    Meter meter = openTelemetry.getMeter("org.alim.order");

    ordersCreated = meter.counterBuilder("orders.created")
            .setDescription("Number of orders created")
            .build();

    orderCreationFailures = meter.counterBuilder("orders.creation.failures")
            .setDescription("Number of order creation failures")
            .build();

    paymentSuccess = meter.counterBuilder("orders.payment.success")
            .setDescription("Number of successful payments")
            .build();

    orderCreationDuration = meter.histogramBuilder("orders.creation.duration")
            .setDescription("Order creation duration")
            .setUnit("s")
            .setExplicitBucketBoundariesAdvice(
                    List.of(0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0))
            .build();

    // One series per (circuit breaker, state); the current state has value 1, the others 0.
    meter.gaugeBuilder("resilience4j.circuitbreaker.state")
            .setDescription("Circuit breaker state, 1 for the current state")
            .ofLongs()
            .buildWithCallback(measurement -> {
              for (CircuitBreaker breaker : circuitBreakers.getAllCircuitBreakers()) {
                for (CircuitBreaker.State state : CircuitBreaker.State.values()) {
                  measurement.record(
                          breaker.getState() == state ? 1 : 0,
                          Attributes.of(NAME, breaker.getName(), STATE, state.name().toLowerCase()));
                }
              }
            });
  }

  public void ordersCreated() {
    ordersCreated.add(1);
  }

  public void orderCreationFailure() {
    orderCreationFailures.add(1);
  }

  public void orderPaymentSuccess() {
    paymentSuccess.add(1);
  }

  public void recordOrderCreationDuration(long nanos) {
    orderCreationDuration.record(nanos / (double) TimeUnit.SECONDS.toNanos(1));
  }
}
