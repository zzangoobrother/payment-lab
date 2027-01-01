package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 복원할 포인트를 예약 배분에 나눈다. 만료가 늦은 적립분부터, 만료가 같으면 Lot ID가 큰 것부터 채운다.
 * 쓸 때는 만료가 빠른 것부터 썼으므로, 남은 사용분을 먼저 만료될 것으로 본다. 아무것도 바꾸지 않는다.
 */
public final class RestoreAllocator {

    /** 배분 하나에서 이번에 복원할 몫. */
    public record LotRestore(long reservationLotId, long lotId, Money amount) {
    }

    private RestoreAllocator() {
    }

    /**
     * @param lots 배분이 가리키는 Lot. 호출자가 잠근다
     * @throws IllegalStateException 배분의 남은 복원 가능액 합이 요청액보다 작을 때
     */
    public static List<LotRestore> allocate(List<PointReservationLot> allocations, Map<Long, PointLot> lots,
            Money amount) {
        Money left = Amounts.requirePositive(amount);
        Comparator<PointReservationLot> latestExpiryFirst = Comparator
                .comparing((PointReservationLot allocation) -> lots.get(allocation.lotId()).expiresAt())
                .thenComparing(PointReservationLot::lotId)
                .reversed();
        List<LotRestore> restores = new ArrayList<>();
        for (PointReservationLot allocation : allocations.stream().sorted(latestExpiryFirst).toList()) {
            Money remaining = allocation.remaining();
            if (!remaining.isPositive()) {
                continue;
            }
            Money taken = remaining.isGreaterThan(left) ? left : remaining;
            restores.add(new LotRestore(allocation.id(), allocation.lotId(), taken));
            left = left.minus(taken);
            if (!left.isPositive()) {
                return List.copyOf(restores);
            }
        }
        throw new IllegalStateException("배분의 남은 복원 가능액이 부족합니다");
    }
}
