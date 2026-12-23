package com.paymentlab.point.application;

import com.paymentlab.point.domain.LotAllocation;
import com.paymentlab.point.domain.LotAllocator;
import com.paymentlab.point.domain.PointAccount;
import com.paymentlab.point.domain.PointLedgerAction;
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
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 포인트 예약·확정·해제·복원. 트랜잭션은 호출자가 연다.
 * 잠금 순서는 예약 → 계정 → Lot(ID 오름차순)이며, Lot은 잠금 조회로만 읽는다.
 * Lot 만료를 판정하는 예약·복원은 잠금을 모두 얻은 뒤에 시각을 읽는다. 잠금을 기다리는 사이 만료된 Lot을
 * 유효하다고 보지 않기 위해서다.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class PointReservationService {

    private final PointAccountRepository accounts;
    private final PointLotRepository lots;
    private final PointLedgerRepository ledger;
    private final PointReservationRepository reservations;
    private final PointReservationLotRepository reservationLots;
    private final Clock clock;

    public PointReservationService(PointAccountRepository accounts, PointLotRepository lots,
            PointLedgerRepository ledger, PointReservationRepository reservations,
            PointReservationLotRepository reservationLots, Clock clock) {
        this.accounts = accounts;
        this.lots = lots;
        this.ledger = ledger;
        this.reservations = reservations;
        this.reservationLots = reservationLots;
        this.clock = clock;
    }

    /**
     * 만료가 가까운 Lot부터 예약한다(설계 5.2).
     *
     * @throws InsufficientPointsException 계정이 없거나 사용 가능 잔액·유효 Lot 가용액이 부족할 때. 아무것도 만들지 않는다
     */
    public PointReservation reserve(long legId, long memberId, Money amount) {
        PointAccount account = accounts.findForUpdate(memberId)
                .filter(found -> !amount.isGreaterThan(found.available()))
                .orElseThrow(InsufficientPointsException::new);
        Map<Long, PointLot> locked = byId(lots.findAllOfMemberForUpdate(memberId));
        Instant now = clock.instant();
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

    /** Leg의 예약 ID. 예약이 없으면 빈 값이다. 아무것도 바꾸지 않는다. */
    public Optional<Long> reservationId(long legId) {
        return reservations.findByLegIdForUpdate(legId).map(PointReservation::id);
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
        HeldCheck check = checkHeld(reservation, memberId, amount);
        if (check.mismatch() != null) {
            return blocked(switch (check.mismatch()) {
                case MEMBER -> ConfirmBlock.MEMBER_MISMATCH;
                case AMOUNT -> ConfirmBlock.AMOUNT_MISMATCH;
                case ALLOCATION -> ConfirmBlock.ALLOCATION_MISMATCH;
                case LOT -> ConfirmBlock.LOT_MISMATCH;
                case RESERVED -> ConfirmBlock.RESERVED_UNDERFLOW;
            });
        }

        reservation.confirm(now);
        check.allocations().forEach(
                allocation -> check.locked().get(allocation.lotId()).confirm(allocation.amount()));
        check.account().confirm(amount, now);
        ledger.save(PointLedgerEntry.use(memberId, amount, legId, now));
        return new ConfirmResult.Confirmed(reservation);
    }

    /**
     * 예약을 해제한다. 원장에는 남기지 않는다. 이미 RELEASED면 아무것도 바꾸지 않고 Released다.
     * 안전하게 해제할 수 없으면 아무것도 바꾸지 않고 Skipped를 돌려준다. 예외를 던지지 않는 것은
     * 포인트 손상 때문에 호출자 트랜잭션의 카드 결과 기록이 롤백되지 않게 하기 위해서다(설계 5.7).
     * memberId와 amount는 호출자가 결제 원본(Payment 회원, POINT Leg 금액)에서 넘기며, 예약이 이와 다르면 해제하지 않는다.
     */
    public ReleaseResult release(long legId, long memberId, Money amount, Instant now) {
        PointReservation reservation = reservations.findByLegIdForUpdate(legId).orElse(null);
        if (reservation == null) {
            return skipped(ReleaseBlock.NO_RESERVATION);
        }
        if (reservation.status() == PointReservationStatus.RELEASED) {
            return new ReleaseResult.Released();
        }
        if (reservation.status() != PointReservationStatus.HELD) {
            return skipped(ReleaseBlock.NOT_HELD);
        }
        HeldCheck check = checkHeld(reservation, memberId, amount);
        if (check.mismatch() != null) {
            return skipped(switch (check.mismatch()) {
                case MEMBER -> ReleaseBlock.MEMBER_MISMATCH;
                case AMOUNT -> ReleaseBlock.AMOUNT_MISMATCH;
                case ALLOCATION -> ReleaseBlock.ALLOCATION_MISMATCH;
                case LOT -> ReleaseBlock.LOT_MISMATCH;
                case RESERVED -> ReleaseBlock.RESERVED_UNDERFLOW;
            });
        }

        reservation.release(now);
        check.allocations().forEach(
                allocation -> check.locked().get(allocation.lotId()).release(allocation.amount()));
        check.account().release(amount, now);
        return new ReleaseResult.Released();
    }

    /**
     * 확정한 포인트를 원래 Lot으로 복원한다(설계 5.6). 이미 만료된 Lot의 몫은 같은 트랜잭션에서 만료한다.
     * 이미 RESTORED면 회원·금액·RESTORE 원장이 기대값과 맞는지 확인한 뒤 아무것도 바꾸지 않고 ALREADY_RESTORED다.
     * 상태만 RESTORED이고 근거가 없으면 예외다. 결제 원장(payment_entry)은 호출자가 쓴다.
     * memberId와 amount는 호출자가 결제 원본(Payment 회원, POINT Leg 금액)에서 넘긴다.
     * 검사를 모두 마친 뒤에 상태를 바꾼다.
     *
     * @throws IllegalStateException 예약·계정이 없거나, CONFIRMED·RESTORED가 아니거나, 예약의 회원·금액이 결제 기대값과
     *         다르거나, USE 원장이 없거나 어긋나거나, 배분 합계가 예약 금액과 다르거나, 배분 Lot이 회원 소유가 아니거나,
     *         Lot의 적립액을 넘겨 복원하게 될 때. 이미 RESTORED인데 회원·금액·RESTORE 원장이 어긋날 때
     */
    public RestoreOutcome restore(long legId, long memberId, Money amount) {
        PointReservation reservation = reservations.findByLegIdForUpdate(legId)
                .orElseThrow(() -> new IllegalStateException("포인트 예약이 없습니다: legId=" + legId));
        boolean alreadyRestored = reservation.status() == PointReservationStatus.RESTORED;
        if (!alreadyRestored && reservation.status() != PointReservationStatus.CONFIRMED) {
            throw new IllegalStateException("확정되지 않은 예약은 복원할 수 없습니다: reservationId=" + reservation.id());
        }
        if (reservation.memberId() != memberId || !reservation.amount().equals(amount)) {
            throw new IllegalStateException("예약이 결제 기대값과 다릅니다: reservationId=" + reservation.id());
        }
        if (alreadyRestored) {
            if (!hasLegLedger(legId, PointLedgerAction.RESTORE, memberId, amount.value())) {
                throw new IllegalStateException("RESTORE 원장이 없거나 예약과 다릅니다: reservationId=" + reservation.id());
            }
            return RestoreOutcome.ALREADY_RESTORED;
        }
        PointAccount account = accounts.findForUpdate(memberId)
                .orElseThrow(() -> new IllegalStateException("포인트 계정이 없습니다: reservationId=" + reservation.id()));
        boolean used = hasLegLedger(legId, PointLedgerAction.USE, memberId, -amount.value());
        if (!used) {
            throw new IllegalStateException("USE 원장이 없거나 예약과 다릅니다: reservationId=" + reservation.id());
        }
        List<PointReservationLot> allocations = allocationsOf(reservation);
        if (!sumsTo(allocations, amount)) {
            throw new IllegalStateException("배분 합계가 예약 금액과 다릅니다: reservationId=" + reservation.id());
        }
        Map<Long, PointLot> locked = lockLots(memberId, allocations);
        if (!coversAll(locked, allocations)) {
            throw new IllegalStateException("배분 Lot이 예약 회원의 것이 아닙니다: reservationId=" + reservation.id());
        }
        if (allocations.stream().anyMatch(allocation -> {
            PointLot lot = locked.get(allocation.lotId());
            return allocation.amount().isGreaterThan(lot.earnedAmount().minus(lot.remaining()));
        })) {
            throw new IllegalStateException("Lot의 적립액을 넘겨 복원할 수 없습니다: reservationId=" + reservation.id());
        }

        Instant now = clock.instant();
        reservation.restore(now);
        allocations.forEach(allocation -> locked.get(allocation.lotId()).restore(allocation.amount()));
        account.credit(amount, now);
        ledger.save(PointLedgerEntry.restore(memberId, amount, legId, now));

        for (PointReservationLot allocation : allocations) {
            PointLot lot = locked.get(allocation.lotId());
            if (lot.isExpiredAt(now)) {
                lot.expire(allocation.amount());
                account.debit(allocation.amount(), now);
                ledger.save(PointLedgerEntry.expireRestored(memberId, allocation.amount(), allocation.id(), now));
            }
        }
        return RestoreOutcome.RESTORED;
    }

    /** POINT Leg를 참조하는 원장 행이 회원·부호 있는 금액까지 맞게 있는지 본다. */
    private boolean hasLegLedger(long legId, PointLedgerAction action, long memberId, long signedDelta) {
        // ref_type 열은 대소문자를 구분하지 않는 정렬이라 조회된 값을 Java에서 다시 비교한다
        return ledger
                .findByRefTypeAndRefIdAndAction(PointLedgerEntry.PAYMENT_LEG_REF_TYPE, Long.toString(legId), action)
                .filter(entry -> PointLedgerEntry.PAYMENT_LEG_REF_TYPE.equals(entry.refType())
                        && entry.memberId() == memberId && entry.signedDelta() == signedDelta)
                .isPresent();
    }

    /** 확정·해제가 함께 쓰는 검사의 어긋난 지점. 선언 순서가 검사 순서다. */
    private enum HeldMismatch {
        MEMBER, AMOUNT, ALLOCATION, LOT, RESERVED
    }

    /** 검사 결과. mismatch가 null이면 나머지 값으로 확정·해제할 수 있고, 아니면 나머지는 null이다. */
    private record HeldCheck(HeldMismatch mismatch, PointAccount account, List<PointReservationLot> allocations,
            Map<Long, PointLot> locked) {

        static HeldCheck failed(HeldMismatch mismatch) {
            return new HeldCheck(mismatch, null, null, null);
        }
    }

    /** HELD 예약을 안전하게 확정·해제할 수 있는지 검사하며 계정·Lot을 잠근다(설계 5.7). 아무것도 바꾸지 않는다. */
    private HeldCheck checkHeld(PointReservation reservation, long memberId, Money amount) {
        if (reservation.memberId() != memberId) {
            return HeldCheck.failed(HeldMismatch.MEMBER);
        }
        if (!reservation.amount().equals(amount)) {
            return HeldCheck.failed(HeldMismatch.AMOUNT);
        }
        PointAccount account = accounts.findForUpdate(memberId).orElse(null);
        List<PointReservationLot> allocations = allocationsOf(reservation);
        if (!sumsTo(allocations, amount)) {
            return HeldCheck.failed(HeldMismatch.ALLOCATION);
        }
        Map<Long, PointLot> locked = lockLots(memberId, allocations);
        if (!coversAll(locked, allocations)) {
            return HeldCheck.failed(HeldMismatch.LOT);
        }
        if (!isReservedEnough(account, amount, allocations, locked)) {
            return HeldCheck.failed(HeldMismatch.RESERVED);
        }
        return new HeldCheck(null, account, allocations, locked);
    }

    private List<PointReservationLot> allocationsOf(PointReservation reservation) {
        return reservationLots.findByReservationIdOrderByLotIdAsc(reservation.id());
    }

    /** 배분 합계가 금액과 같은지 본다. 더하지 않고 빼 나가므로 손상된 값이 long 범위를 넘지 않는다. */
    private static boolean sumsTo(List<PointReservationLot> allocations, Money amount) {
        Money remaining = amount;
        for (PointReservationLot allocation : allocations) {
            if (allocation.amount().isGreaterThan(remaining)) {
                return false;
            }
            remaining = remaining.minus(allocation.amount());
        }
        return !allocations.isEmpty() && remaining.value() == 0;
    }

    /** 회원 소유의 배분 Lot만 잠근다. 예약 금액은 0보다 크므로, 합계 검사를 통과한 배분은 비어 있지 않다. */
    private Map<Long, PointLot> lockLots(long memberId, List<PointReservationLot> allocations) {
        return byId(lots.findAllOfMemberByIdInForUpdate(memberId,
                allocations.stream().map(PointReservationLot::lotId).toList()));
    }

    /** 배분이 가리키는 Lot이 모두 잠겼는지 본다. 없거나 다른 회원의 Lot이면 false. */
    private static boolean coversAll(Map<Long, PointLot> locked, List<PointReservationLot> allocations) {
        return allocations.stream().allMatch(allocation -> locked.containsKey(allocation.lotId()));
    }

    /** 확정·해제로 빼더라도 계정과 Lot의 reserved가 음수가 되지 않는지 본다. 계정이 없으면 false. */
    private static boolean isReservedEnough(PointAccount account, Money amount,
            List<PointReservationLot> allocations, Map<Long, PointLot> locked) {
        return account != null && !amount.isGreaterThan(account.reserved())
                && allocations.stream().noneMatch(
                        allocation -> allocation.amount().isGreaterThan(locked.get(allocation.lotId()).reserved()));
    }

    private static Map<Long, PointLot> byId(List<PointLot> locked) {
        return locked.stream().collect(Collectors.toMap(PointLot::id, Function.identity()));
    }

    private static ReleaseResult skipped(ReleaseBlock reason) {
        return new ReleaseResult.Skipped(reason);
    }

    private static ConfirmResult blocked(ConfirmBlock reason) {
        return new ConfirmResult.Blocked(reason);
    }
}
