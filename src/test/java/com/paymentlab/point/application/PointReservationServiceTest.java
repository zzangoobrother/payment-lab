package com.paymentlab.point.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.point.domain.PointReservation;
import com.paymentlab.point.domain.PointReservationStatus;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.PointInvariants;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

class PointReservationServiceTest extends IntegrationTest {

    private static final long MEMBER = 7L;
    private static final long OTHER = 8L;

    @Autowired
    private PointReservationService service;

    @Autowired
    private TransactionTemplate transactions;

    private int legSequence;
    /** 예약을 한 번에 다 복원하는 도우미가 다시 부를 때 같은 취소 건을 쓰게 한다. */
    private final Map<Long, Long> fullCancels = new HashMap<>();

    @Test
    void reserveLocksAccountAndAllocatesByExpiry() {
        long late = testPoints.earn(MEMBER, 15_000, inDays(30));
        long soon = testPoints.earn(MEMBER, 15_000, inDays(10));
        long legId = insertPointLeg();

        PointReservation reservation = reserve(legId, 20_000);

        assertThat(reservation.status()).isEqualTo(PointReservationStatus.HELD);
        assertThat(account()).containsEntry("balance", 30_000L).containsEntry("reserved", 20_000L);
        assertThat(allocations(reservation.id())).containsExactly(
                Map.of("lot_id", late, "amount", 5_000L), Map.of("lot_id", soon, "amount", 15_000L));
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void reserveFailsWhenOnlyExpiredLotsRemain() {
        testPoints.earn(MEMBER, 8_000, inDays(1));
        testPoints.earn(MEMBER, 2_000, inDays(30));
        testTime.advance(Duration.ofDays(1));

        assertInsufficient(insertPointLeg(), 2_001);
        assertThat(reserve(insertPointLeg(), 2_000).amount()).isEqualTo(Money.won(2_000));
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void reserveOverAvailableThrowsAndChangesNothing() {
        testPoints.earn(MEMBER, 10_000, inDays(30));
        reserve(insertPointLeg(), 6_000);

        assertInsufficient(insertPointLeg(), 4_001);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void memberWithoutAccountThrowsAndCreatesNothing() {
        assertInsufficient(insertPointLeg(), 1);

        PointInvariants.Snapshot snapshot = snapshot();
        assertThat(snapshot.accounts()).isEmpty();
        assertThat(snapshot.reservations()).isEmpty();
    }

    @Test
    void callWithoutTransactionIsRejected() {
        assertThatThrownBy(() -> service.release(1L, MEMBER, Money.won(1), testTime.now()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void confirmWritesUseOnce() {
        testPoints.earn(MEMBER, 30_000, inDays(30));
        long legId = insertPointLeg();
        reserve(legId, 20_000);

        ConfirmResult result = confirm(legId, 20_000);

        assertThat(result).isInstanceOfSatisfying(ConfirmResult.Confirmed.class,
                confirmed -> assertThat(confirmed.reservation().amount()).isEqualTo(Money.won(20_000)));
        assertThat(ledger("USE")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("delta", -20_000L)
                .containsEntry("ref_type", "PAYMENT_LEG")
                .containsEntry("ref_id", Long.toString(legId)));
        assertThat(account()).containsEntry("balance", 10_000L).containsEntry("reserved", 0L);
        assertThat(status(legId)).isEqualTo("CONFIRMED");
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void reserveAndConfirmInOneTransaction() {
        testPoints.earn(MEMBER, 30_000, inDays(30));
        long legId = insertPointLeg();

        ConfirmResult result = inTransaction(() -> {
            service.reserve(legId, MEMBER, Money.won(20_000));
            return service.confirm(legId, MEMBER, Money.won(20_000), testTime.now());
        });

        assertThat(result).isInstanceOf(ConfirmResult.Confirmed.class);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void secondConfirmIsBlockedWithoutChanges() {
        testPoints.earn(MEMBER, 30_000, inDays(30));
        long legId = insertPointLeg();
        reserve(legId, 20_000);
        confirm(legId, 20_000);

        assertBlockedUnchanged(legId, MEMBER, 20_000, ConfirmBlock.NOT_HELD);
        assertThat(ledger("USE")).hasSize(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void confirmedWithoutUseIsBlocked() {
        long legId = reservedLeg();
        jdbcTemplate.update("UPDATE point_reservation SET status = 'CONFIRMED' WHERE leg_id = ?", legId);

        assertBlockedUnchanged(legId, MEMBER, 20_000, ConfirmBlock.NOT_HELD);
        assertThat(ledger("USE")).isEmpty();
    }

    @Test
    void confirmBlockedWhenNoReservation() {
        testPoints.earn(MEMBER, 30_000, inDays(30));

        assertBlockedUnchanged(insertPointLeg(), MEMBER, 20_000, ConfirmBlock.NO_RESERVATION);
    }

    @Test
    void confirmBlockedWhenMemberDiffers() {
        long legId = reservedLeg();

        assertBlockedUnchanged(legId, MEMBER + 1, 20_000, ConfirmBlock.MEMBER_MISMATCH);
    }

    @Test
    void confirmBlockedLeavesAllPointRowsUntouched() {
        long legId = reservedLeg();
        jdbcTemplate.update("UPDATE point_reservation SET amount = 19999 WHERE leg_id = ?", legId);

        assertBlockedUnchanged(legId, MEMBER, 20_000, ConfirmBlock.AMOUNT_MISMATCH);
    }

    @Test
    void confirmBlockedWhenAllocationSumDiffers() {
        long legId = reservedLeg();
        jdbcTemplate.update("UPDATE point_reservation_lot SET amount = amount - 1");

        assertBlockedUnchanged(legId, MEMBER, 20_000, ConfirmBlock.ALLOCATION_MISMATCH);
    }

    @Test
    void confirmBlockedWhenAllocationIsEmpty() {
        long legId = reservedLeg();
        jdbcTemplate.update("DELETE FROM point_reservation_lot");

        assertBlockedUnchanged(legId, MEMBER, 20_000, ConfirmBlock.ALLOCATION_MISMATCH);
    }

    @Test
    void confirmBlockedWhenLotReservedIsShort() {
        long legId = reservedLeg();
        jdbcTemplate.update("UPDATE point_lot SET reserved = reserved - 1");

        assertBlockedUnchanged(legId, MEMBER, 20_000, ConfirmBlock.RESERVED_UNDERFLOW);
    }

    @Test
    void confirmBlockedWhenAccountReservedIsShort() {
        long legId = reservedLeg();
        jdbcTemplate.update("UPDATE point_account SET reserved = reserved - 1");

        assertBlockedUnchanged(legId, MEMBER, 20_000, ConfirmBlock.RESERVED_UNDERFLOW);
    }

    @Test
    void confirmBlockedWhenNotHeld() {
        long legId = reservedLeg();
        release(legId);

        assertBlockedUnchanged(legId, MEMBER, 20_000, ConfirmBlock.NOT_HELD);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void confirmUsesReservedLotEvenIfExpiredSinceReservation() {
        testPoints.earn(MEMBER, 30_000, inDays(1));
        long legId = insertPointLeg();
        reserve(legId, 20_000);
        testTime.advance(Duration.ofDays(2));

        assertThat(confirm(legId, 20_000)).isInstanceOf(ConfirmResult.Confirmed.class);
        assertThat(ledger("EXPIRE")).isEmpty();
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void releaseRestoresAvailableWithoutLedger() {
        long legId = reservedLeg();

        assertThat(release(legId)).isEqualTo(new ReleaseResult.Released());
        PointInvariants.Snapshot released = snapshot();
        assertThat(release(legId)).isEqualTo(new ReleaseResult.Released());

        assertThat(snapshot()).isEqualTo(released);
        assertThat(account()).containsEntry("balance", 30_000L).containsEntry("reserved", 0L);
        assertThat(status(legId)).isEqualTo("RELEASED");
        assertThat(ledger("USE")).isEmpty();
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void releaseSkipsCorruptedReservationWithoutChanges() {
        testPoints.earn(MEMBER, 100_000, inDays(30));
        long sumMismatch = insertPointLeg();
        long sumMismatchReservation = reserve(sumMismatch, 20_000).id();
        jdbcTemplate.update("UPDATE point_reservation_lot SET amount = amount - 1 WHERE reservation_id = ?",
                sumMismatchReservation);
        long amountChanged = insertPointLeg();
        reserve(amountChanged, 20_000);
        jdbcTemplate.update("UPDATE point_reservation SET amount = 19999 WHERE leg_id = ?", amountChanged);
        long emptyAllocation = insertPointLeg();
        long emptyReservation = reserve(emptyAllocation, 20_000).id();
        jdbcTemplate.update("DELETE FROM point_reservation_lot WHERE reservation_id = ?", emptyReservation);
        long confirmed = insertPointLeg();
        reserve(confirmed, 20_000);
        confirm(confirmed, 20_000);

        assertSkippedUnchanged(sumMismatch, ReleaseBlock.ALLOCATION_MISMATCH);
        assertSkippedUnchanged(amountChanged, ReleaseBlock.AMOUNT_MISMATCH);
        assertSkippedUnchanged(emptyAllocation, ReleaseBlock.ALLOCATION_MISMATCH);
        assertSkippedUnchanged(confirmed, ReleaseBlock.NOT_HELD);
        assertSkippedUnchanged(insertPointLeg(), ReleaseBlock.NO_RESERVATION);
    }

    @Test
    void releaseSkipsWhenLotReservedIsShort() {
        long legId = reservedLeg();
        jdbcTemplate.update("UPDATE point_lot SET reserved = reserved - 1");

        assertSkippedUnchanged(legId, ReleaseBlock.RESERVED_UNDERFLOW);
    }

    @Test
    void releaseSkipsWhenAccountReservedIsShort() {
        long legId = reservedLeg();
        jdbcTemplate.update("UPDATE point_account SET reserved = reserved - 1");

        assertSkippedUnchanged(legId, ReleaseBlock.RESERVED_UNDERFLOW);
    }

    @Test
    void restoreReturnsToOriginalLotsOnce() {
        long first = testPoints.earn(MEMBER, 15_000, inDays(10));
        long second = testPoints.earn(MEMBER, 15_000, inDays(30));
        long legId = insertPointLeg();
        reserve(legId, 20_000);
        confirm(legId, 20_000);

        assertThat(restore(legId)).isEqualTo(RestoreOutcome.RESTORED);
        PointInvariants.Snapshot restored = snapshot();
        assertThat(restore(legId)).isEqualTo(RestoreOutcome.ALREADY_RESTORED);

        assertThat(snapshot()).isEqualTo(restored);
        assertThat(ledger("RESTORE")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("delta", 20_000L)
                .containsEntry("ref_type", "PAYMENT_CANCEL")
                .containsEntry("ref_id", Long.toString(fullCancels.get(legId))));
        assertThat(ledger("EXPIRE")).isEmpty();
        assertThat(remaining(first)).isEqualTo(15_000);
        assertThat(remaining(second)).isEqualTo(15_000);
        assertThat(status(legId)).isEqualTo("RESTORED");
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void alreadyRestoredWithoutMatchingEvidenceThrows() {
        long legId = reservedLeg();
        confirm(legId, 20_000);
        restore(legId);
        assertRestoreThrowsUnchanged(legId, MEMBER + 1, 20_000, "결제 기대값");

        jdbcTemplate.update("UPDATE point_ledger SET delta = 19999 WHERE action = 'RESTORE'");
        assertRestoreThrowsUnchanged(legId, MEMBER, 20_000, "RESTORE 원장");

        jdbcTemplate.update("UPDATE point_ledger SET delta = 20000, member_id = ? WHERE action = 'RESTORE'", OTHER);
        assertRestoreThrowsUnchanged(legId, MEMBER, 20_000, "RESTORE 원장");

        jdbcTemplate.update("UPDATE point_ledger SET member_id = ?, ref_type = 'payment_cancel'"
                + " WHERE action = 'RESTORE'", MEMBER);
        assertRestoreThrowsUnchanged(legId, MEMBER, 20_000, "RESTORE 원장");
    }

    @Test
    void restoreToExpiredLotExpiresImmediately() {
        long expiring = testPoints.earn(MEMBER, 15_000, inDays(1));
        long alive = testPoints.earn(MEMBER, 15_000, inDays(30));
        long legId = insertPointLeg();
        long reservationId = reserve(legId, 20_000).id();
        confirm(legId, 20_000);
        testTime.advance(Duration.ofDays(1));

        restore(legId);

        long restoreLotId = jdbcTemplate.queryForObject("SELECT x.id FROM point_restore_lot x"
                + " JOIN point_reservation_lot rl ON rl.id = x.reservation_lot_id"
                + " WHERE rl.reservation_id = ? AND rl.lot_id = ?", Long.class, reservationId, expiring);
        assertThat(ledger("RESTORE")).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("delta", 20_000L));
        assertThat(ledger("EXPIRE")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("delta", -15_000L)
                .containsEntry("ref_type", "CANCEL_RESTORE")
                .containsEntry("ref_id", Long.toString(restoreLotId)));
        assertThat(remaining(expiring)).isZero();
        assertThat(remaining(alive)).isEqualTo(15_000);
        assertThat(account()).containsEntry("balance", 15_000L);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void restoreWithAllocationMismatchThrowsWithoutChanges() {
        long legId = reservedLeg();
        confirm(legId, 20_000);
        jdbcTemplate.update("UPDATE point_reservation_lot SET amount = amount - 1");

        assertRestoreThrowsUnchanged(legId);
    }

    @Test
    void restoreOverEarnedAmountThrowsWithoutChanges() {
        long legId = reservedLeg();
        confirm(legId, 20_000);
        jdbcTemplate.update("UPDATE point_lot SET remaining = earned_amount");

        assertRestoreThrowsUnchanged(legId);
    }

    @Test
    void restoreOfHeldReservationThrows() {
        long legId = reservedLeg();
        PointInvariants.Snapshot before = snapshot();

        assertThatThrownBy(() -> restore(legId)).isInstanceOf(IllegalStateException.class);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void confirmBlockedWhenAllocationPointsToAnotherMembersLot() {
        long legId = redirectedToOtherMembersLot(false);
        PointInvariants.Snapshot mine = snapshot();
        PointInvariants.Snapshot others = snapshot(OTHER);

        ConfirmResult result = confirm(legId, 5_000);

        assertThat(result).isEqualTo(new ConfirmResult.Blocked(ConfirmBlock.LOT_MISMATCH));
        assertThat(snapshot()).isEqualTo(mine);
        assertThat(snapshot(OTHER)).isEqualTo(others);
    }

    @Test
    void releaseSkippedWhenAllocationPointsToAnotherMembersLot() {
        long legId = redirectedToOtherMembersLot(false);
        PointInvariants.Snapshot mine = snapshot();
        PointInvariants.Snapshot others = snapshot(OTHER);

        ReleaseResult result = release(legId, MEMBER, 5_000);

        assertThat(result).isEqualTo(new ReleaseResult.Skipped(ReleaseBlock.LOT_MISMATCH));
        assertThat(snapshot()).isEqualTo(mine);
        assertThat(snapshot(OTHER)).isEqualTo(others);
    }

    @Test
    void restoreThrowsWhenAllocationPointsToAnotherMembersLot() {
        long legId = redirectedToOtherMembersLot(true);
        PointInvariants.Snapshot mine = snapshot();
        PointInvariants.Snapshot others = snapshot(OTHER);

        assertThatThrownBy(() -> restore(legId, MEMBER, 5_000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("배분 Lot");
        assertThat(snapshot()).isEqualTo(mine);
        assertThat(snapshot(OTHER)).isEqualTo(others);
    }

    @Test
    void releaseSkippedOnMemberOrAmountMismatch() {
        long legId = reservedLeg();
        PointInvariants.Snapshot before = snapshot();

        assertThat(release(legId, MEMBER + 1, 20_000))
                .isEqualTo(new ReleaseResult.Skipped(ReleaseBlock.MEMBER_MISMATCH));
        assertThat(release(legId, MEMBER, 19_999))
                .isEqualTo(new ReleaseResult.Skipped(ReleaseBlock.AMOUNT_MISMATCH));
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void restoreThrowsOnMemberMismatch() {
        long legId = reservedLeg();
        confirm(legId, 20_000);

        assertRestoreThrowsUnchanged(legId, MEMBER + 1, 20_000, "결제 기대값");
    }

    @Test
    void restoreThrowsWhenReservationAndAllocationInflatedTogether() {
        testPoints.earn(MEMBER, 40_000, inDays(30));
        long legId = insertPointLeg();
        long reservationId = reserve(legId, 20_000).id();
        confirm(legId, 20_000);
        long otherLeg = insertPointLeg();
        reserve(otherLeg, 20_000);
        confirm(otherLeg, 20_000);
        jdbcTemplate.update("UPDATE point_reservation SET amount = 30000 WHERE id = ?", reservationId);
        jdbcTemplate.update("UPDATE point_reservation_lot SET amount = 30000 WHERE reservation_id = ?",
                reservationId);

        assertRestoreThrowsUnchanged(legId, MEMBER, 20_000, "결제 기대값");
        // 기대값까지 부풀려져도 USE 원장의 차감액과 맞지 않는다
        assertRestoreThrowsUnchanged(legId, MEMBER, 30_000, "USE 원장");
    }

    @Test
    void restoreThrowsWhenUseLedgerMissingOrDifferent() {
        long legId = reservedLeg();
        confirm(legId, 20_000);

        jdbcTemplate.update("UPDATE point_ledger SET delta = -19999 WHERE action = 'USE'");
        assertRestoreThrowsUnchanged(legId, MEMBER, 20_000, "USE 원장");

        jdbcTemplate.update("UPDATE point_ledger SET delta = -20000, member_id = ? WHERE action = 'USE'", OTHER);
        assertRestoreThrowsUnchanged(legId, MEMBER, 20_000, "USE 원장");

        jdbcTemplate.update("DELETE FROM point_ledger WHERE action = 'USE'");
        assertRestoreThrowsUnchanged(legId, MEMBER, 20_000, "USE 원장");
    }

    @Test
    void restoreThrowsWhenUseLedgerRefTypeDiffersOnlyInCase() {
        long legId = reservedLeg();
        confirm(legId, 20_000);
        jdbcTemplate.update("UPDATE point_ledger SET ref_type = 'payment_leg' WHERE action = 'USE'");

        assertRestoreThrowsUnchanged(legId, MEMBER, 20_000, "USE 원장");
    }

    @Test
    void releaseSkippedWhenReservationAndAllocationInflatedTogether() {
        testPoints.earn(MEMBER, 40_000, inDays(30));
        long legId = insertPointLeg();
        long reservationId = reserve(legId, 20_000).id();
        reserve(insertPointLeg(), 20_000);
        jdbcTemplate.update("UPDATE point_reservation SET amount = 30000 WHERE id = ?", reservationId);
        jdbcTemplate.update("UPDATE point_reservation_lot SET amount = 30000 WHERE reservation_id = ?",
                reservationId);

        assertSkippedUnchanged(legId, ReleaseBlock.AMOUNT_MISMATCH);
    }

    @Test
    void allocationSumOverflowIsMismatch() {
        for (int i = 0; i < 3; i++) {
            testPoints.earn(MEMBER, 15_000, inDays(10 + i));
        }
        long confirmedLeg = insertPointLeg();
        long confirmedReservation = reserve(confirmedLeg, 20_000).id();
        confirm(confirmedLeg, 20_000);
        long heldLeg = insertPointLeg();
        long heldReservation = reserve(heldLeg, 20_000).id();
        overflowAllocations(confirmedReservation);
        overflowAllocations(heldReservation);

        assertBlockedUnchanged(heldLeg, MEMBER, 20_000, ConfirmBlock.ALLOCATION_MISMATCH);
        assertSkippedUnchanged(heldLeg, ReleaseBlock.ALLOCATION_MISMATCH);
        assertRestoreThrowsUnchanged(confirmedLeg, MEMBER, 20_000, "배분 합계");
    }

    /** C-10: 만료가 늦은 적립분부터 채우고, 만료된 적립분의 몫은 복원한 뒤 만료한다. */
    @Test
    void restoresInThreePartsLatestExpiryFirst() {
        long expiring = testPoints.earn(MEMBER, 10_000, inDays(1));
        long middle = testPoints.earn(MEMBER, 10_000, inDays(10));
        long late = testPoints.earn(MEMBER, 10_000, inDays(30));
        long legId = insertPointLeg();
        long reservationId = reserve(legId, 25_000).id();
        confirm(legId, 25_000);
        testTime.advance(Duration.ofDays(1));

        assertThat(restorePart(legId, 25_000, newCancel(legId, 8_000), 8_000)).isEqualTo(RestoreOutcome.RESTORED);
        assertRemaining(expiring, 0, middle, 3_000, late, 10_000);
        assertThat(restored(reservationId)).containsExactly(0L, 3_000L, 5_000L);
        assertThat(status(legId)).isEqualTo("CONFIRMED");
        assertThat(ledger("EXPIRE")).isEmpty();
        PointInvariants.check(jdbcTemplate, MEMBER);

        restorePart(legId, 25_000, newCancel(legId, 7_000), 7_000);
        assertRemaining(expiring, 0, middle, 10_000, late, 10_000);
        assertThat(restored(reservationId)).containsExactly(0L, 10_000L, 5_000L);
        assertThat(status(legId)).isEqualTo("CONFIRMED");
        PointInvariants.check(jdbcTemplate, MEMBER);

        long last = newCancel(legId, 10_000);
        restorePart(legId, 25_000, last, 10_000);
        assertRemaining(expiring, 0, middle, 10_000, late, 10_000);
        assertThat(restored(reservationId)).containsExactly(10_000L, 10_000L, 5_000L);
        assertThat(status(legId)).isEqualTo("RESTORED");
        assertThat(ledger("RESTORE")).extracting(row -> row.get("delta")).containsExactly(8_000L, 7_000L, 10_000L);
        assertThat(ledger("EXPIRE")).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("delta", -10_000L));
        assertThat(account()).containsEntry("balance", 20_000L);
        PointInvariants.check(jdbcTemplate, MEMBER);

        // 모두 복원돼 RESTORED가 된 뒤에도 같은 취소 건의 재호출은 아무것도 바꾸지 않는다
        PointInvariants.Snapshot before = snapshot();
        assertThat(restorePart(legId, 25_000, last, 10_000)).isEqualTo(RestoreOutcome.ALREADY_RESTORED);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    void sameCancelRestoresOnce() {
        long legId = reservedLeg();
        confirm(legId, 20_000);
        long cancelId = newCancel(legId, 5_000);
        assertThat(restorePart(legId, 20_000, cancelId, 5_000)).isEqualTo(RestoreOutcome.RESTORED);
        PointInvariants.Snapshot before = snapshot();

        assertThat(restorePart(legId, 20_000, cancelId, 5_000)).isEqualTo(RestoreOutcome.ALREADY_RESTORED);
        assertThat(snapshot()).isEqualTo(before);
        assertRestorePartThrowsUnchanged(legId, cancelId, 6_000, "RESTORE 원장");

        jdbcTemplate.update("UPDATE point_restore_lot SET amount = 4999 WHERE cancel_id = ?", cancelId);
        assertRestorePartThrowsUnchanged(legId, cancelId, 5_000, "RESTORE 원장");
    }

    @Test
    void restoreBeyondRemainingFails() {
        long legId = reservedLeg();
        confirm(legId, 20_000);
        restorePart(legId, 20_000, newCancel(legId, 15_000), 15_000);

        assertRestorePartThrowsUnchanged(legId, newCancel(legId, 5_001), 5_001, "남은 복원 가능액");
    }

    @Test
    void restoreKeepsConcurrentUseAndEarn() {
        long first = testPoints.earn(MEMBER, 30_000, inDays(30));
        long legId = insertPointLeg();
        reserve(legId, 20_000);
        confirm(legId, 20_000);
        restorePart(legId, 20_000, newCancel(legId, 5_000), 5_000);

        long otherLeg = insertPointLeg();
        reserve(otherLeg, 12_000);
        long earned = testPoints.earn(MEMBER, 4_000, inDays(5));
        PointInvariants.check(jdbcTemplate, MEMBER);

        restorePart(legId, 20_000, newCancel(legId, 15_000), 15_000);

        assertThat(account()).containsEntry("balance", 34_000L).containsEntry("reserved", 12_000L);
        assertThat(remaining(first)).isEqualTo(30_000);
        assertThat(remaining(earned)).isEqualTo(4_000);
        assertThat(ledger("RESTORE")).extracting(row -> row.get("delta")).containsExactly(5_000L, 15_000L);
        assertThat(status(legId)).isEqualTo("RESTORED");
        assertThat(status(otherLeg)).isEqualTo("HELD");
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    /** point_restore_lot.cancel_id는 FK라 실제 취소 건이 있어야 한다. 한 결제에 여러 건을 만들 수 있게 완료 상태로 넣는다. */
    private long newCancel(long legId, long pointAmount) {
        LocalDateTime at = LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
        jdbcTemplate.update("INSERT INTO payment_cancel (payment_id, card_amount, point_amount, status, created_at,"
                + " completed_at) SELECT payment_id, 0, ?, 'COMPLETED', ?, ? FROM payment_leg WHERE id = ?",
                pointAmount, at, at, legId);
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment_cancel", Long.class);
    }

    private RestoreOutcome restorePart(long legId, long legAmount, long cancelId, long amount) {
        return inTransaction(() -> service.restore(legId, MEMBER, Money.won(legAmount), cancelId, Money.won(amount)));
    }

    private void assertRestorePartThrowsUnchanged(long legId, long cancelId, long amount, String message) {
        PointInvariants.Snapshot before = snapshot();
        assertThatThrownBy(() -> restorePart(legId, 20_000, cancelId, amount))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(message);
        assertThat(snapshot()).isEqualTo(before);
    }

    private void assertRemaining(long lot1, long amount1, long lot2, long amount2, long lot3, long amount3) {
        assertThat(List.of(remaining(lot1), remaining(lot2), remaining(lot3)))
                .containsExactly(amount1, amount2, amount3);
    }

    private List<Long> restored(long reservationId) {
        return jdbcTemplate.queryForList("SELECT restored_amount FROM point_reservation_lot"
                + " WHERE reservation_id = ? ORDER BY lot_id", Long.class, reservationId);
    }

    /** 두 Lot에 걸친 배분액을 합산이 long 범위를 넘는 값으로 바꾼다. */
    private void overflowAllocations(long reservationId) {
        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM point_reservation_lot WHERE reservation_id = ? ORDER BY lot_id", Long.class,
                reservationId);
        assertThat(ids).hasSize(2);
        jdbcTemplate.update("UPDATE point_reservation_lot SET amount = ? WHERE id = ?", Long.MAX_VALUE, ids.get(0));
        jdbcTemplate.update("UPDATE point_reservation_lot SET amount = 1 WHERE id = ?", ids.get(1));
    }

    /**
     * 두 회원이 5,000P씩 예약(confirmed면 확정까지)한 뒤, MEMBER의 배분이 OTHER의 Lot을 가리키게 한다.
     * OTHER의 Lot에도 예약분·복원 여유가 있어 금액 검사로는 걸러지지 않는다.
     */
    private long redirectedToOtherMembersLot(boolean confirmed) {
        testPoints.earn(MEMBER, 10_000, inDays(30));
        long othersLot = testPoints.earn(OTHER, 10_000, inDays(30));
        long legId = insertPointLeg();
        long reservationId = reserve(legId, 5_000).id();
        long othersLeg = insertPointLeg();
        inTransaction(() -> service.reserve(othersLeg, OTHER, Money.won(5_000)));
        if (confirmed) {
            confirm(legId, 5_000);
            inTransaction(() -> service.confirm(othersLeg, OTHER, Money.won(5_000), testTime.now()));
        }
        jdbcTemplate.update("UPDATE point_reservation_lot SET lot_id = ? WHERE reservation_id = ?", othersLot,
                reservationId);
        return legId;
    }

    private long reservedLeg() {
        testPoints.earn(MEMBER, 30_000, inDays(30));
        long legId = insertPointLeg();
        reserve(legId, 20_000);
        return legId;
    }

    private <T> T inTransaction(Supplier<T> action) {
        return transactions.execute(status -> action.get());
    }

    private PointReservation reserve(long legId, long amount) {
        return inTransaction(() -> service.reserve(legId, MEMBER, Money.won(amount)));
    }

    private ConfirmResult confirm(long legId, long amount) {
        return inTransaction(() -> service.confirm(legId, MEMBER, Money.won(amount), testTime.now()));
    }

    private ReleaseResult release(long legId) {
        return release(legId, MEMBER, 20_000);
    }

    private ReleaseResult release(long legId, long memberId, long amount) {
        return inTransaction(() -> service.release(legId, memberId, Money.won(amount), testTime.now()));
    }

    private RestoreOutcome restore(long legId) {
        return restore(legId, MEMBER, 20_000);
    }

    private RestoreOutcome restore(long legId, long memberId, long amount) {
        long cancelId = fullCancels.computeIfAbsent(legId, id -> newCancel(id, amount));
        return inTransaction(
                () -> service.restore(legId, memberId, Money.won(amount), cancelId, Money.won(amount)));
    }

    private void assertInsufficient(long legId, long amount) {
        PointInvariants.Snapshot before = snapshot();
        assertThatThrownBy(() -> reserve(legId, amount)).isInstanceOf(InsufficientPointsException.class);
        assertThat(snapshot()).isEqualTo(before);
    }

    private void assertBlockedUnchanged(long legId, long memberId, long amount, ConfirmBlock reason) {
        PointInvariants.Snapshot before = snapshot();
        ConfirmResult result = inTransaction(
                () -> service.confirm(legId, memberId, Money.won(amount), testTime.now()));
        assertThat(result).isEqualTo(new ConfirmResult.Blocked(reason));
        assertThat(snapshot()).isEqualTo(before);
    }

    private void assertSkippedUnchanged(long legId, ReleaseBlock reason) {
        PointInvariants.Snapshot before = snapshot();
        assertThat(release(legId)).isEqualTo(new ReleaseResult.Skipped(reason));
        assertThat(snapshot()).isEqualTo(before);
    }

    private void assertRestoreThrowsUnchanged(long legId) {
        PointInvariants.Snapshot before = snapshot();
        assertThatThrownBy(() -> restore(legId)).isInstanceOf(IllegalStateException.class);
        assertThat(snapshot()).isEqualTo(before);
    }

    private void assertRestoreThrowsUnchanged(long legId, long memberId, long amount, String message) {
        PointInvariants.Snapshot before = snapshot();
        assertThatThrownBy(() -> restore(legId, memberId, amount))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(message);
        assertThat(snapshot()).isEqualTo(before);
    }

    private PointInvariants.Snapshot snapshot() {
        return snapshot(MEMBER);
    }

    private PointInvariants.Snapshot snapshot(long memberId) {
        return PointInvariants.snapshot(jdbcTemplate, memberId);
    }

    private Instant inDays(int days) {
        return testTime.now().plus(Duration.ofDays(days));
    }

    private long insertPointLeg() {
        LocalDateTime at = LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
        jdbcTemplate.update("INSERT INTO payment (order_ref, channel, member_id, amount, currency, card_group,"
                + " status, version, created_at, updated_at)"
                + " VALUES (?, 'ONLINE', ?, 5000, 'KRW', 'DEFAULT', 'PROCESSING', 0, ?, ?)",
                "o-" + ++legSequence, MEMBER, at, at);
        long paymentId = jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment", Long.class);
        jdbcTemplate.update("INSERT INTO payment_leg (payment_id, method, amount, status, version)"
                + " VALUES (?, 'POINT', 5000, 'PROCESSING', 0)", paymentId);
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment_leg", Long.class);
    }

    private Map<String, Object> account() {
        return jdbcTemplate.queryForMap("SELECT balance, reserved FROM point_account WHERE member_id = ?", MEMBER);
    }

    private List<Map<String, Object>> allocations(long reservationId) {
        return jdbcTemplate.queryForList(
                "SELECT lot_id, amount FROM point_reservation_lot WHERE reservation_id = ? ORDER BY lot_id",
                reservationId);
    }

    private List<Map<String, Object>> ledger(String action) {
        return jdbcTemplate.queryForList("SELECT * FROM point_ledger WHERE action = ? ORDER BY id", action);
    }

    private String status(long legId) {
        return jdbcTemplate.queryForObject("SELECT status FROM point_reservation WHERE leg_id = ?", String.class,
                legId);
    }

    private long remaining(long lotId) {
        return jdbcTemplate.queryForObject("SELECT remaining FROM point_lot WHERE id = ?", Long.class, lotId);
    }
}
