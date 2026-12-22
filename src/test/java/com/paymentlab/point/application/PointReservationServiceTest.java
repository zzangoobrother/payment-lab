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
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

class PointReservationServiceTest extends IntegrationTest {

    private static final long MEMBER = 7L;

    @Autowired
    private PointReservationService service;

    @Autowired
    private TransactionTemplate transactions;

    private int legSequence;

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
        assertThatThrownBy(() -> service.release(1L, testTime.now()))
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
            service.reserve(legId, MEMBER, Money.won(20_000), testTime.now());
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
        assertSkippedUnchanged(amountChanged, ReleaseBlock.ALLOCATION_MISMATCH);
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

        restore(legId);
        PointInvariants.Snapshot restored = snapshot();
        restore(legId);

        assertThat(snapshot()).isEqualTo(restored);
        assertThat(ledger("RESTORE")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("delta", 20_000L)
                .containsEntry("ref_id", Long.toString(legId)));
        assertThat(ledger("EXPIRE")).isEmpty();
        assertThat(remaining(first)).isEqualTo(15_000);
        assertThat(remaining(second)).isEqualTo(15_000);
        assertThat(status(legId)).isEqualTo("RESTORED");
        PointInvariants.check(jdbcTemplate, MEMBER);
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

        long reservationLotId = jdbcTemplate.queryForObject(
                "SELECT id FROM point_reservation_lot WHERE reservation_id = ? AND lot_id = ?", Long.class,
                reservationId, expiring);
        assertThat(ledger("RESTORE")).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("delta", 20_000L));
        assertThat(ledger("EXPIRE")).singleElement().satisfies(row -> assertThat(row)
                .containsEntry("delta", -15_000L)
                .containsEntry("ref_type", "RESTORE_LOT")
                .containsEntry("ref_id", Long.toString(reservationLotId)));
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
        return inTransaction(() -> service.reserve(legId, MEMBER, Money.won(amount), testTime.now()));
    }

    private ConfirmResult confirm(long legId, long amount) {
        return inTransaction(() -> service.confirm(legId, MEMBER, Money.won(amount), testTime.now()));
    }

    private ReleaseResult release(long legId) {
        return inTransaction(() -> service.release(legId, testTime.now()));
    }

    private void restore(long legId) {
        transactions.executeWithoutResult(status -> service.restore(legId, testTime.now()));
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

    private PointInvariants.Snapshot snapshot() {
        return PointInvariants.snapshot(jdbcTemplate, MEMBER);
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
