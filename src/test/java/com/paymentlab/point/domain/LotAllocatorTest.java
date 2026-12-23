package com.paymentlab.point.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class LotAllocatorTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:00Z");

    private static PointLot lot(long id, long amount, Duration untilExpiry) {
        PointLot lot = PointLot.earn(1L, "earn-" + id, Money.won(amount), NOW.plus(untilExpiry), NOW);
        ReflectionTestUtils.setField(lot, "id", id);
        return lot;
    }

    @Test
    void allocatesNearestExpiryFirstAndSkipsExpired() {
        PointLot lot1 = lot(1, 5_000, Duration.ofDays(3));
        PointLot lot2 = lot(2, 3_000, Duration.ofDays(1));
        PointLot lot3 = lot(3, 9_000, Duration.ofSeconds(-1));

        assertThat(LotAllocator.allocate(List.of(lot1, lot2, lot3), Money.won(6_000), NOW).orElseThrow())
                .containsExactly(new LotAllocation(lot2.id(), Money.won(3_000)),
                        new LotAllocation(lot1.id(), Money.won(3_000)));
        // 배분은 Lot을 바꾸지 않는다
        assertThat(List.of(lot1, lot2, lot3)).allSatisfy(l -> assertThat(l.reserved()).isEqualTo(Money.ZERO));
    }

    @Test
    void lotExpiringExactlyNowIsExpired() {
        PointLot lot = lot(1, 5_000, Duration.ZERO);

        assertThat(lot.isExpiredAt(NOW)).isTrue();
        assertThat(lot.isExpiredAt(NOW.minusNanos(1_000))).isFalse();
        assertThat(LotAllocator.allocate(List.of(lot), Money.won(1), NOW)).isEmpty();
    }

    @Test
    void insufficientSpendableReturnsEmpty() {
        PointLot lot = lot(1, 5_000, Duration.ofDays(1));
        lot.reserve(Money.won(4_000));

        assertThat(LotAllocator.allocate(List.of(lot), Money.won(1_001), NOW)).isEmpty();
        assertThat(LotAllocator.allocate(List.of(lot), Money.won(1_000), NOW).orElseThrow())
                .containsExactly(new LotAllocation(1, Money.won(1_000)));
    }

    @Test
    void tieOnExpiryUsesLowerIdFirst() {
        PointLot higher = lot(9, 5_000, Duration.ofDays(1));
        PointLot lower = lot(4, 5_000, Duration.ofDays(1));

        assertThat(LotAllocator.allocate(List.of(higher, lower), Money.won(6_000), NOW).orElseThrow())
                .containsExactly(new LotAllocation(4, Money.won(5_000)), new LotAllocation(9, Money.won(1_000)));
    }

    @Test
    void lotOperationsKeepInvariantsOnViolation() {
        PointLot lot = lot(1, 5_000, Duration.ofDays(1));
        lot.reserve(Money.won(3_000));

        assertThatThrownBy(() -> lot.reserve(Money.won(2_001))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> lot.confirm(Money.won(3_001))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> lot.release(Money.won(3_001))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> lot.restore(Money.won(1))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> lot.expire(Money.won(2_001))).isInstanceOf(IllegalStateException.class);
        assertThat(lot.remaining()).isEqualTo(Money.won(5_000));
        assertThat(lot.reserved()).isEqualTo(Money.won(3_000));
        assertThat(lot.spendable()).isEqualTo(Money.won(2_000));
    }

    @Test
    void lotConfirmReleaseRestoreAndExpireMoveAmounts() {
        PointLot lot = lot(1, 5_000, Duration.ofDays(1));
        lot.reserve(Money.won(3_000));
        lot.confirm(Money.won(2_000));
        lot.release(Money.won(1_000));

        assertThat(lot.remaining()).isEqualTo(Money.won(3_000));
        assertThat(lot.reserved()).isEqualTo(Money.ZERO);

        lot.restore(Money.won(2_000));
        lot.expire(Money.won(2_000));

        assertThat(lot.remaining()).isEqualTo(Money.won(3_000));
        assertThat(lot.earnedAmount()).isEqualTo(Money.won(5_000));
    }
}
