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

        String first = PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD, point), "GENERAL");
        String second = PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(point, CARD), "GENERAL");

        assertThat(first).hasSize(64).matches("[0-9a-f]{64}").isEqualTo(second);
        assertThat(PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD), "GENERAL"))
                .isEqualTo(PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD), "GENERAL"));
    }

    @Test
    void hashDiffersWhenAmountDiffers() {
        String base = PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD), "GENERAL");
        String other = PayloadHasher.hash("O-1001", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(70_000))), "GENERAL");

        assertThat(other).isNotEqualTo(base);
    }

    @Test
    void generalHashEqualsLegacyHash() {
        // 2c 이전 hash("O-1001", ONLINE, [CARD 80000])의 고정값 = SHA-256("O-1001|ONLINE|CARD:80000")
        assertThat(PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD), "GENERAL"))
                .isEqualTo("86cbdd658edfbe30068a719f8f93fdf3840bdfc173f7cd23ddfbfd00fd461674");
    }

    @Test
    void nonGeneralCardGroupChangesHash() {
        String general = PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD), "GENERAL");

        assertThat(PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD), "PREMIUM")).isNotEqualTo(general);
        assertThat(PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD), "PREMIUM"))
                .isNotEqualTo(PayloadHasher.hash("O-1001", Channel.ONLINE, List.of(CARD), "GOLD"));
    }

    @Test
    void cancelHashWithoutItemsIsUnchanged() {
        assertThat(PayloadHasher.hashCancel(1001, null)).isEqualTo(PayloadHasher.hashCancel(1001));
    }

    @Test
    void cancelHashIgnoresItemOrder() {
        assertThat(PayloadHasher.hashCancel(1001, List.of("B", "A")))
                .isEqualTo(PayloadHasher.hashCancel(1001, List.of("A", "B")))
                .isNotEqualTo(PayloadHasher.hashCancel(1001))
                .isNotEqualTo(PayloadHasher.hashCancel(1002, List.of("A", "B")));
    }

    @Test
    void cancelHashKeepsItemBoundaries() {
        assertThat(PayloadHasher.hashCancel(1001, List.of("A|1:B")))
                .isNotEqualTo(PayloadHasher.hashCancel(1001, List.of("A", "B")));
    }
}
