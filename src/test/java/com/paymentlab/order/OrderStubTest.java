package com.paymentlab.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class OrderStubTest {

    @Test
    void assignsActivePayment() {
        OrderStub order = OrderStub.of("ORD-1", Channel.POS, 7L, Money.won(80000),
                Instant.parse("2026-12-14T00:00:00Z"));
        assertThat(order.activePaymentId()).isNull();

        order.assignActivePayment(42L);
        assertThat(order.activePaymentId()).isEqualTo(42L);
        assertThat(order.amount()).isEqualTo(Money.won(80000));
    }

    @Test
    void rejectsZeroOrderAmount() {
        assertThatThrownBy(() -> OrderStub.of("ORD-1", Channel.POS, 7L, Money.ZERO, Instant.now()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
