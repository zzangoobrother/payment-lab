package com.paymentlab.point.application;

import com.paymentlab.point.domain.LotAllocation;
import com.paymentlab.point.domain.LotAllocator;
import com.paymentlab.point.domain.PointAccount;
import com.paymentlab.point.domain.PointLedgerEntry;
import com.paymentlab.point.domain.PointLot;
import com.paymentlab.point.domain.PointReservation;
import com.paymentlab.point.domain.PointReservationLot;
import com.paymentlab.point.domain.PointReservationStatus;
import com.paymentlab.point.infrastructure.PointAccountRepository;
import com.paymentlab.point.infrastructure.PointLedgerRepository;
import com.paymentlab.point.infrastructure.PointLotRepository;
import com.paymentlab.point.infrastructure.PointReservationLotRepository;
import com.paymentlab.point.infrastructure.PointReservationRepository;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 포인트 예약·확정·해제·복원. 트랜잭션은 호출자가 연다.
 * 잠금 순서는 예약 → 계정 → Lot(ID 오름차순)이며, Lot은 잠금 조회로만 읽는다.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class PointReservationService {

    private final PointAccountRepository accounts;
    private final PointLotRepository lots;
    private final PointLedgerRepository ledger;
    private final PointReservationRepository reservations;
    private final PointReservationLotRepository reservationLots;

    public PointReservationService(PointAccountRepository accounts, PointLotRepository lots,
            PointLedgerRepository ledger, PointReservationRepository reservations,
            PointReservationLotRepository reservationLots) {
        this.accounts = accounts;
        this.lots = lots;
        this.ledger = ledger;
        this.reservations = reservations;
        this.reservationLots = reservationLots;
    }

    /**
     * 만료가 가까운 Lot부터 예약한다(설계 5.2).
     *
     * @throws InsufficientPointsException 계정이 없거나 사용 가능 잔액·유효 Lot 가용액이 부족할 때. 아무것도 만들지 않는다
     */
    public PointReservation reserve(long legId, long memberId, Money amount, Instant now) {
        PointAccount account = accounts.findForUpdate(memberId)
                .filter(found -> !amount.isGreaterThan(found.available()))
                .orElseThrow(InsufficientPointsException::new);
        Map<Long, PointLot> locked = byId(lots.findAllOfMemberForUpdate(memberId));
        List<LotAllocation> allocations = LotAllocator.allocate(List.copyOf(locked.values()), amount, now)
                .orElseThrow(InsufficientPointsException::new);

        PointReservation reservation = reservations.save(PointReservation.hold(legId, memberId, amount, now));
        for (LotAllocation allocation : allocations) {
            locked.get(allocation.lotId()).reserve(allocation.amount());
            reservationLots.save(PointReservationLot.of(reservation.id(), allocation));
        }
        account.reserve(amount, now);
        return reservation;
    }

    /**
     * HELD 예약을 확정한다. 설계 5.7의 조건이 하나라도 어긋나면 아무것도 바꾸지 않고 Blocked를 돌려준다.
     * 이미 확정된 예약도 NOT_HELD다. Lot 만료는 다시 검사하지 않는다(사용 자격은 예약 시점에 확정).
     */
    public ConfirmResult confirm(long legId, long memberId, Money amount, Instant now) {
        PointReservation reservation = reservations.findByLegIdForUpdate(legId).orElse(null);
        if (reservation == null) {
            return blocked(ConfirmBlock.NO_RESERVATION);
        }
        if (reservation.status() != PointReservationStatus.HELD) {
            return blocked(ConfirmBlock.NOT_HELD);
        }
        if (reservation.memberId() != memberId) {
            return blocked(ConfirmBlock.MEMBER_MISMATCH);
        }
        if (!reservation.amount().equals(amount)) {
            return blocked(ConfirmBlock.AMOUNT_MISMATCH);
        }

        PointAccount account = accounts.findForUpdate(memberId).orElse(null);
        List<PointReservationLot> allocations = allocationsOf(reservation);
        if (!sumsTo(allocations, amount)) {
            return blocked(ConfirmBlock.ALLOCATION_MISMATCH);
        }
        Map<Long, PointLot> locked = lockLots(allocations);
        if (account == null || amount.isGreaterThan(account.reserved())
                || allocations.stream().anyMatch(
                        allocation -> allocation.amount().isGreaterThan(locked.get(allocation.lotId()).reserved()))) {
            return blocked(ConfirmBlock.RESERVED_UNDERFLOW);
        }

        reservation.confirm(now);
        allocations.forEach(allocation -> locked.get(allocation.lotId()).confirm(allocation.amount()));
        account.confirm(amount, now);
        ledger.save(PointLedgerEntry.use(memberId, amount, legId, now));
        return new ConfirmResult.Confirmed(reservation);
    }

    /**
     * 예약을 해제한다. 원장에는 남기지 않는다. 이미 RELEASED면 아무것도 하지 않는다.
     *
     * @throws IllegalStateException 예약이 없거나 HELD·RELEASED가 아니거나 배분 합계가 예약 금액과 다를 때
     */
    public void release(long legId, Instant now) {
        PointReservation reservation = lockReservation(legId);
        if (!reservation.release(now)) {
            return;
        }
        PointAccount account = lockAccount(reservation);
        List<PointReservationLot> allocations = consistentAllocationsOf(reservation);
        Map<Long, PointLot> locked = lockLots(allocations);

        allocations.forEach(allocation -> locked.get(allocation.lotId()).release(allocation.amount()));
        account.release(reservation.amount(), now);
    }

    /**
     * 확정한 포인트를 원래 Lot으로 복원한다(설계 5.6). 이미 만료된 Lot의 몫은 같은 트랜잭션에서 만료한다.
     * 이미 RESTORED면 아무것도 하지 않는다. 결제 원장(payment_entry)은 호출자가 쓴다.
     *
     * @throws IllegalStateException 예약이 없거나 CONFIRMED·RESTORED가 아니거나 배분 합계가 예약 금액과 다를 때
     */
    public void restore(long legId, Instant now) {
        PointReservation reservation = lockReservation(legId);
        if (!reservation.restore(now)) {
            return;
        }
        long memberId = reservation.memberId();
        PointAccount account = lockAccount(reservation);
        List<PointReservationLot> allocations = consistentAllocationsOf(reservation);
        Map<Long, PointLot> locked = lockLots(allocations);

        allocations.forEach(allocation -> locked.get(allocation.lotId()).restore(allocation.amount()));
        account.credit(reservation.amount(), now);
        ledger.save(PointLedgerEntry.restore(memberId, reservation.amount(), legId, now));

        for (PointReservationLot allocation : allocations) {
            PointLot lot = locked.get(allocation.lotId());
            if (lot.isExpiredAt(now)) {
                lot.expire(allocation.amount());
                account.debit(allocation.amount(), now);
                ledger.save(PointLedgerEntry.expireRestored(memberId, allocation.amount(), allocation.id(), now));
            }
        }
    }

    private PointReservation lockReservation(long legId) {
        return reservations.findByLegIdForUpdate(legId)
                .orElseThrow(() -> new IllegalStateException("포인트 예약이 없습니다: legId=" + legId));
    }

    private PointAccount lockAccount(PointReservation reservation) {
        return accounts.findForUpdate(reservation.memberId())
                .orElseThrow(() -> new IllegalStateException("포인트 계정이 없습니다: reservationId=" + reservation.id()));
    }

    private List<PointReservationLot> allocationsOf(PointReservation reservation) {
        return reservationLots.findByReservationIdOrderByLotIdAsc(reservation.id());
    }

    /** 배분 합계가 어긋난 채로 해제·복원하면 잔액 합계가 조용히 틀어지므로 거부한다. */
    private List<PointReservationLot> consistentAllocationsOf(PointReservation reservation) {
        List<PointReservationLot> allocations = allocationsOf(reservation);
        if (!sumsTo(allocations, reservation.amount())) {
            throw new IllegalStateException("배분 합계가 예약 금액과 다릅니다: reservationId=" + reservation.id());
        }
        return allocations;
    }

    private static boolean sumsTo(List<PointReservationLot> allocations, Money amount) {
        return Money.sum(allocations.stream().map(PointReservationLot::amount).toList()).equals(amount);
    }

    /** 예약 금액은 0보다 크므로, 합계 검사를 통과한 배분은 비어 있지 않다. */
    private Map<Long, PointLot> lockLots(List<PointReservationLot> allocations) {
        return byId(lots.findAllByIdInForUpdate(allocations.stream().map(PointReservationLot::lotId).toList()));
    }

    private static Map<Long, PointLot> byId(List<PointLot> locked) {
        return locked.stream().collect(Collectors.toMap(PointLot::id, Function.identity()));
    }

    private static ConfirmResult blocked(ConfirmBlock reason) {
        return new ConfirmResult.Blocked(reason);
    }
}
