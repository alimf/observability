package org.alim.order.service;

import java.util.UUID;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import org.alim.order.observability.OrderMetrics;
import org.alim.order.api.CreateOrderRequest;
import org.alim.order.api.OrderResponse;
import org.alim.order.api.PageResponse;
import org.alim.order.api.UpdateOrderRequest;
import org.alim.order.domain.Order;
import org.alim.order.domain.OrderNotFoundException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OrderService {

  private final OrderRepository orderRepository;
  private final PaymentClient paymentClient;
  private final OrderMetrics metrics;
  private final TransactionOperations transactions;

  /**
   * Three steps, two short transactions: commit the order as {@code CREATED}, authorize the payment without a
   * transaction (no database connection is held while the provider answers), then commit the outcome. So nobody is
   * charged for an order that isn't stored. An order that stays {@code CREATED} has an unknown payment result: the
   * process or the database failed in between.
   */
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  public OrderResponse create(UUID userId, CreateOrderRequest request) {

    // Templates, because @Transactional on methods of this class would be ignored for calls from within it.
    Order order = transactions.execute(status -> orderRepository.save(Order.create(userId, request.amount())));

    metrics.ordersCreated();

    long startNanos = System.nanoTime();

    try {

      authorizePayment(order);

      return recordPayment(order.getId());

    } catch (RuntimeException exception) {

      metrics.orderCreationFailure();

      throw exception;

    } finally {

        metrics.recordOrderCreationDuration(System.nanoTime() - startNanos);
    }
  }

  private void authorizePayment(Order order) {

    try {

      paymentClient.authorize(order.getId(), order.getAmount());

    } catch (RuntimeException paymentFailure) {

      try {
        transactions.executeWithoutResult(status -> find(order.getId()).markFailed());
      } catch (RuntimeException exception) {
        // The caller still gets the payment error, which is what happened to the order.
        log.error("Payment of order {} failed, but the order could not be marked FAILED", order.getId(), exception);
      }

      throw paymentFailure;
    }

    metrics.orderPaymentSuccess();
  }

  private OrderResponse recordPayment(UUID orderId) {

    try {

      return transactions.execute(status -> {
        Order order = find(orderId);
        order.markPaid();
        return OrderResponse.from(order);
      });

    } catch (RuntimeException exception) {

      // Not FAILED: the customer has been charged.
      log.error("Order {} was paid, but could not be marked PAID and stays CREATED", orderId, exception);

      throw exception;
    }
  }

  private Order find(UUID orderId) {

    return orderRepository
      .findById(orderId)
      .orElseThrow(() -> new OrderNotFoundException(orderId));
  }

    public OrderResponse get(UUID userId, UUID id) {
        return OrderResponse.from(findOwned(userId, id));
    }

    public PageResponse<OrderResponse> list(UUID userId, int page, int size) {

        Pageable pageable = PageRequest.of(
                page,
                size,
                Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by("id"))
        );

        return PageResponse.from(
                orderRepository.findByCustomerId(userId, pageable),
                OrderResponse::from
        );
    }

    @Transactional
    public OrderResponse update(UUID userId, UUID id, UpdateOrderRequest request) {

        Order order = findOwned(userId, id);

        switch (request.status()) {
            case CANCELLED -> order.cancel();
        }

        return OrderResponse.from(order);
    }

    private Order findOwned(UUID userId, UUID id) {

    return orderRepository
            .findByIdAndCustomerId(id, userId)
            .orElseThrow(() -> new OrderNotFoundException(id));
  }
}
