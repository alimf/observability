package org.alim.order.service;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import org.alim.order.api.CreateOrderRequest;
import org.alim.order.api.OrderResponse;
import org.alim.order.api.UpdateOrderRequest;
import org.alim.order.domain.OrderStateException;
import org.alim.order.domain.OrderStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;

/**
 * Real transactions (unlike OrderServiceTest): nobody is charged for an order that isn't stored yet, and no database
 * connection is held while the payment provider answers.
 */
@SpringBootTest
class OrderPaymentFlowTest {

    private static final CreateOrderRequest REQUEST = new CreateOrderRequest(BigDecimal.TEN);

    @Autowired
    private OrderService orderService;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private PaymentClient paymentClient;

    @Test
    void orderIsCommittedBeforeThePaymentAndNoTransactionIsOpenMeanwhile() {

        AtomicReference<Boolean> transactionOpen = new AtomicReference<>();
        AtomicReference<String> storedStatus = new AtomicReference<>();
        willAnswer(call -> {
            transactionOpen.set(TransactionSynchronizationManager.isActualTransactionActive());
            storedStatus.set(jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class,
                    call.<UUID>getArgument(0)));
            return null;
        }).given(paymentClient).authorize(any(), any());

        OrderResponse response = orderService.create(UUID.randomUUID(), REQUEST);

        assertThat(transactionOpen.get()).isFalse();
        assertThat(storedStatus.get()).isEqualTo("CREATED");
        assertThat(response.status()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void orderWithAFailedPaymentIsKeptAsFailed() {

        UUID customer = UUID.randomUUID();
        willThrow(new PaymentException("declined")).given(paymentClient).authorize(any(), any());

        assertThatThrownBy(() -> orderService.create(customer, REQUEST)).isInstanceOf(PaymentException.class);

        assertThat(orderService.list(customer, 0, 10).content())
                .extracting(OrderResponse::status)
                .containsExactly(OrderStatus.FAILED);
    }

    @Test
    void orderCannotBeCancelledWhileItsPaymentIsInProgress() {

        // Otherwise the customer would be charged for a cancelled order.
        UUID customer = UUID.randomUUID();
        AtomicReference<Throwable> cancellation = new AtomicReference<>();
        willAnswer(call -> {
            cancellation.set(catchThrowable(() -> orderService.update(customer, call.getArgument(0),
                    new UpdateOrderRequest(UpdateOrderRequest.Status.CANCELLED))));
            return null;
        }).given(paymentClient).authorize(any(), any());

        OrderResponse response = orderService.create(customer, REQUEST);

        assertThat(cancellation.get()).isInstanceOf(OrderStateException.class);
        assertThat(response.status()).isEqualTo(OrderStatus.PAID);
    }
}
