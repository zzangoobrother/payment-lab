package com.paymentlab.point.domain;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** 만료 예정일이 가까운 Lot부터 배분한다. Lot은 바꾸지 않는다. */
public final class LotAllocator {

    private static final Comparator<PointLot> NEAREST_EXPIRY_FIRST =
            Comparator.comparing(PointLot::expiresAt).thenComparing(PointLot::id);

    private LotAllocator() {
    }

    /**
     * @param lockedLots 호출자가 잠근 회원의 Lot. 만료됐거나 가용액이 없는 Lot은 건너뛴다.
     * @return 배분 결과. 유효 Lot의 가용 합계가 요청액보다 작으면 {@code Optional.empty()}
     */
    public static Optional<List<LotAllocation>> allocate(List<PointLot> lockedLots, Money amount, Instant now) {
        Money left = Amounts.requirePositive(amount);
        List<PointLot> usable = lockedLots.stream()
                .filter(lot -> !lot.isExpiredAt(now) && lot.spendable().isPositive())
                .sorted(NEAREST_EXPIRY_FIRST)
                .toList();
        List<LotAllocation> allocations = new ArrayList<>();
        for (PointLot lot : usable) {
            Money taken = lot.spendable().isGreaterThan(left) ? left : lot.spendable();
            allocations.add(new LotAllocation(lot.id(), taken));
            left = left.minus(taken);
            if (!left.isPositive()) {
                return Optional.of(List.copyOf(allocations));
            }
        }
        return Optional.empty();
    }
}
