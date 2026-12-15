package com.paymentlab.shared.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.util.List;
import org.junit.jupiter.api.Test;

class PayloadHasherTest {

    private static final LegSpec CARD = new LegSpec(PaymentMethod.CARD, Money.won(80_000));

    @Test
    void hashIsStableAndIgnoresLegOrder() {
        LegSpec point = new LegSpec(PaymentMethod.POINT, Money.won(1_000));

        String first = PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD, point));
        String second = PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(point, CARD));

        assertThat(first).hasSize(64).matches("[0-9a-f]{64}").isEqualTo(second);
        assertThat(PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD)))
                .isEqualTo(PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD)));
    }

    @Test
    void hashDiffersWhenAmountDiffers() {
        String base = PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD));
        String other = PayloadHasher.hash("O-1001", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(70_000))));

        assertThat(other).isNotEqualTo(base);
    }
}
