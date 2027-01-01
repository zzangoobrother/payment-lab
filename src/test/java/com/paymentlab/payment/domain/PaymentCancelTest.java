package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class PaymentCancelTest {

    private static final Instant NOW = Instant.parse("2027-01-01T00:00:00Z");

    private static PaymentCancel inProgress() {
        return PaymentCancel.start(1L, Money.won(30_000), Money.won(10_000), 5L, NOW);
    }

    @Test
    void startsInProgressWithShares() {
        PaymentCancel cancel = inProgress();

        assertThat(cancel.status()).isEqualTo(CancelStatus.IN_PROGRESS);
        assertThat(cancel.cardAmount()).isEqualTo(Money.won(30_000));
        assertThat(cancel.pointAmount()).isEqualTo(Money.won(10_000));
    }

    @Test
    void amountsMustSumToPositive() {
        assertThatThrownBy(() -> PaymentCancel.start(1L, Money.ZERO, Money.ZERO, null, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(PaymentCancel.start(1L, Money.ZERO, Money.won(1), null, NOW).status())
                .isEqualTo(CancelStatus.IN_PROGRESS);
    }

    @Test
    void closesOnlyOnceFromInProgress() {
        List<Consumer<PaymentCancel>> transitions = List.of(cancel -> cancel.complete(NOW),
                cancel -> cancel.reject(NOW), cancel -> cancel.markNotProcessed(NOW));
        List<CancelStatus> targets = List.of(CancelStatus.COMPLETED, CancelStatus.REJECTED,
                CancelStatus.NOT_PROCESSED);
        for (int i = 0; i < transitions.size(); i++) {
            PaymentCancel cancel = inProgress();
            transitions.get(i).accept(cancel);

            assertThat(cancel.status()).isEqualTo(targets.get(i));
            assertThat(ReflectionTestUtils.getField(cancel, "completedAt")).isEqualTo(NOW);
            for (Consumer<PaymentCancel> again : transitions) {
                assertThatThrownBy(() -> again.accept(cancel)).isInstanceOf(IllegalStateException.class);
            }
            assertThat(cancel.status()).isEqualTo(targets.get(i));
        }
    }
}
