package org.alim.order.service;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The configurable failure rate that controlled workloads rely on (docs/instrumentation-strategy.md 13). */
class SimulatedPaymentClientTest {

    @Test
    void neverFailsAtRateZero() {

        SimulatedPaymentClient client = new SimulatedPaymentClient(0.0);

        for (int i = 0; i < 5; i++) {
            assertThatCode(() -> client.authorize(UUID.randomUUID(), BigDecimal.TEN)).doesNotThrowAnyException();
        }
    }

    @Test
    void alwaysFailsAtRateOne() {

        SimulatedPaymentClient client = new SimulatedPaymentClient(1.0);

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> client.authorize(UUID.randomUUID(), BigDecimal.TEN))
                    .isInstanceOf(PaymentException.class);
        }
    }

    @Test
    void rejectsRatesOutsideZeroToOne() {

        assertThatIllegalArgumentException().isThrownBy(() -> new SimulatedPaymentClient(-0.1));
        assertThatIllegalArgumentException().isThrownBy(() -> new SimulatedPaymentClient(1.5));
    }
}
