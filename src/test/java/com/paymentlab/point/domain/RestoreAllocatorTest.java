package com.paymentlab.point.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.point.domain.RestoreAllocator.LotRestore;
import com.paymentlab.shared.money.Money;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class RestoreAllocatorTest {

    private static final Instant NOW = Instant.parse("2027-01-01T00:00:00Z");

    private static PointLot lot(long id, Duration untilExpiry) {
        PointLot lot = PointLot.earn(1L, "earn-" + id, Money.won(10_000), NOW.plus(untilExpiry), NOW);
        ReflectionTestUtils.setField(lot, "id", id);
        return lot;
    }

    private static PointReservationLot allocation(long id, long lotId, long amount, long restored) {
        PointReservationLot allocation = PointReservationLot.of(1L, new LotAllocation(lotId, Money.won(amount)));
        ReflectionTestUtils.setField(allocation, "id", id);
        if (restored > 0) {
            allocation.restore(Money.won(restored));
        }
        return allocation;
    }

    @Test
    void restoresLatestExpiryFirst() {
        Map<Long, PointLot> lots = Map.of(1L, lot(1, Duration.ofDays(1)), 2L, lot(2, Duration.ofDays(30)),
                3L, lot(3, Duration.ofDays(10)));

        assertThat(RestoreAllocator.allocate(List.of(allocation(11, 1, 5_000, 0), allocation(12, 2, 3_000, 0),
                allocation(13, 3, 4_000, 0)), lots, Money.won(8_000)))
                .containsExactly(new LotRestore(12, 2, Money.won(3_000)), new LotRestore(13, 3, Money.won(4_000)),
                        new LotRestore(11, 1, Money.won(1_000)));
    }

    @Test
    void sameExpiryUsesHigherLotIdFirst() {
        Map<Long, PointLot> lots = Map.of(4L, lot(4, Duration.ofDays(1)), 9L, lot(9, Duration.ofDays(1)));

        assertThat(RestoreAllocator.allocate(List.of(allocation(11, 4, 5_000, 0), allocation(12, 9, 5_000, 0)), lots,
                Money.won(6_000)))
                .containsExactly(new LotRestore(12, 9, Money.won(5_000)), new LotRestore(11, 4, Money.won(1_000)));
    }

    @Test
    void usesOnlyWhatIsLeftOfPartlyRestoredAllocations() {
        Map<Long, PointLot> lots = Map.of(1L, lot(1, Duration.ofDays(1)), 2L, lot(2, Duration.ofDays(30)),
                3L, lot(3, Duration.ofDays(60)));
        List<PointReservationLot> allocations = List.of(allocation(11, 1, 5_000, 0), allocation(12, 2, 3_000, 2_000),
                allocation(13, 3, 4_000, 4_000));

        assertThat(RestoreAllocator.allocate(allocations, lots, Money.won(3_000)))
                .containsExactly(new LotRestore(12, 2, Money.won(1_000)), new LotRestore(11, 1, Money.won(2_000)));
        // 배분은 아무것도 바꾸지 않는다
        assertThat(allocations.get(1).restoredAmount()).isEqualTo(Money.won(2_000));
    }

    @Test
    void amountBeyondRemainingFails() {
        Map<Long, PointLot> lots = Map.of(1L, lot(1, Duration.ofDays(1)));

        assertThatThrownBy(() -> RestoreAllocator.allocate(List.of(allocation(11, 1, 5_000, 2_000)), lots,
                Money.won(3_001)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("남은 복원 가능액");
    }
}
