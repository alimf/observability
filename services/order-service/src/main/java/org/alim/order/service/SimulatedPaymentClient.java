package org.alim.order.service;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.opentelemetry.instrumentation.annotations.SpanAttribute;
import io.opentelemetry.instrumentation.annotations.WithSpan;
import lombok.extern.slf4j.Slf4j;

/**
 * Stand-in for a real payment gateway integration. Simulates network latency
 * and a realistic failure rate so the metrics/alerts/dashboards in this
 * project have something meaningful to react to. The failure rate
 * ({@code app.payment.failure-rate}, default 0.1) can be raised for controlled
 * workloads, e.g. 1.0 opens the circuit breaker (docs/instrumentation-strategy.md 13).
 */
@Component
@Slf4j
public class SimulatedPaymentClient implements PaymentClient {

  private final double failureRate;

  public SimulatedPaymentClient(@Value("${app.payment.failure-rate:0.1}") double failureRate) {

    if (failureRate < 0 || failureRate > 1) {
      throw new IllegalArgumentException("app.payment.failure-rate must be between 0 and 1, was " + failureRate);
    }
    this.failureRate = failureRate;
  }

  @Override
  @Retry(name = "paymentClient")
  @CircuitBreaker(name = "paymentClient")
  // Woven by the OpenTelemetry agent into the method itself, i.e. inside the Retry aspect,
  // so every retry attempt gets its own span.
  @WithSpan("payment authorize")
  public void authorize(@SpanAttribute("order.id") UUID orderId, BigDecimal amount) {

    simulateNetworkLatency();

    if (ThreadLocalRandom.current().nextDouble() < failureRate) {
      log.warn("Payment authorization declined for order {}", orderId);
      throw new PaymentException("Payment gateway declined authorization for order " + orderId);
    }
  }

  private void simulateNetworkLatency() {
    try {
      Thread.sleep(ThreadLocalRandom.current().nextLong(20, 150));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PaymentException("Payment authorization interrupted", e);
    }
  }
}
