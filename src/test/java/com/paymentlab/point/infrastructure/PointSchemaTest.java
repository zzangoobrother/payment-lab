package com.paymentlab.point.infrastructure;

import static com.paymentlab.support.ConstraintViolations.MYSQL_DUPLICATE_ENTRY;
import static com.paymentlab.support.ConstraintViolations.assertViolation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.paymentlab.point.domain.LotAllocation;
import com.paymentlab.point.domain.PointAccount;
import com.paymentlab.point.domain.PointLedgerEntry;
import com.paymentlab.point.domain.PointLot;
import com.paymentlab.point.domain.PointReservation;
import com.paymentlab.point.domain.PointReservationLot;
import com.paymentlab.point.domain.PointReservationStatus;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.TestTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class PointSchemaTest extends IntegrationTest {

    private static final int MYSQL_CHECK_VIOLATED = 3819;
    private static final long MEMBER = 7L;
    private static final Instant NOW = TestTime.BASE_TIME;
    private static final Instant LATER = NOW.plus(Duration.ofDays(1));
    private static final LocalDateTime AT = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

    @Autowired
    private PointAccountRepository accounts;

    @Autowired
    private PointLotRepository lots;

    @Autowired
    private PointLedgerRepository ledger;

    @Autowired
    private PointReservationRepository reservations;

    @Autowired
    private PointReservationLotRepository reservationLots;

    @Autowired
    private TransactionTemplate transactions;

    private long insertPointLeg() {
        jdbcTemplate.update("INSERT INTO payment (order_ref, channel, member_id, amount, currency, card_group,"
                + " status, version, created_at, updated_at)"
                + " VALUES ('o-1', 'ONLINE', ?, 5000, 'KRW', 'DEFAULT', 'PROCESSING', 0, ?, ?)", MEMBER, AT, AT);
        long paymentId = jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment", Long.class);
        jdbcTemplate.update("INSERT INTO payment_leg (payment_id, method, amount, status, version)"
                + " VALUES (?, 'POINT', 5000, 'PROCESSING', 0)", paymentId);
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM payment_leg", Long.class);
    }

    @Test
    void accountReservedAboveBalanceIsRejected() {
        Throwable thrown = catchThrowable(() -> jdbcTemplate.update("INSERT INTO point_account"
                + " (member_id, balance, reserved, version, created_at, updated_at) VALUES (?, 100, 101, 0, ?, ?)",
                MEMBER, AT, AT));

        assertViolation(thrown, MYSQL_CHECK_VIOLATED, "chk_point_account_amounts");
    }

    @Test
    void duplicateUseLedgerForSameLegIsRejected() {
        ledger.saveAndFlush(PointLedgerEntry.use(MEMBER, Money.won(100), 5L, NOW));

        assertViolation(catchThrowable(() -> ledger.saveAndFlush(
                PointLedgerEntry.use(MEMBER, Money.won(100), 5L, NOW))),
                MYSQL_DUPLICATE_ENTRY, "uk_point_ledger_ref_action");
        // 참조가 같아도 action이 다르면 허용된다. 지금의 복원은 다른 참조를 쓰므로 같은 참조의 행을 직접 만든다
        assertThat(jdbcTemplate.update("INSERT INTO point_ledger (member_id, action, delta, ref_type, ref_id,"
                + " created_at) VALUES (?, 'RESTORE', 100, 'PAYMENT_LEG', '5', ?)", MEMBER, AT)).isEqualTo(1);
    }

    @Test
    void duplicateEarnRefIsRejected() {
        lots.saveAndFlush(PointLot.earn(MEMBER, "earn-1", Money.won(100), LATER, NOW));

        assertViolation(catchThrowable(() -> lots.saveAndFlush(
                PointLot.earn(MEMBER + 1, "earn-1", Money.won(100), LATER, NOW))),
                MYSQL_DUPLICATE_ENTRY, "uk_point_lot_earn_ref");
        // 대소문자가 다르면 다른 참조다(utf8mb4_0900_bin)
        lots.saveAndFlush(PointLot.earn(MEMBER, "EARN-1", Money.won(100), LATER, NOW));
    }

    @Test
    void secondReservationForSameLegIsRejected() {
        long legId = insertPointLeg();
        reservations.saveAndFlush(PointReservation.hold(legId, MEMBER, Money.won(100), NOW));

        assertViolation(catchThrowable(() -> reservations.saveAndFlush(
                PointReservation.hold(legId, MEMBER, Money.won(100), NOW))),
                MYSQL_DUPLICATE_ENTRY, "uk_point_reservation_leg");
    }

    @Test
    void reservationAmountMustBePositive() {
        long id = reservations.saveAndFlush(
                PointReservation.hold(insertPointLeg(), MEMBER, Money.won(100), NOW)).id();

        for (long amount : new long[] {0, -1}) {
            assertViolation(catchThrowable(() -> jdbcTemplate.update(
                    "UPDATE point_reservation SET amount = ? WHERE id = ?", amount, id)),
                    MYSQL_CHECK_VIOLATED, "chk_point_reservation_amount");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT amount FROM point_reservation WHERE id = ?", Long.class, id)).isEqualTo(100L);
        }
    }

    @Test
    void reservationStatusCheckIsCaseSensitive() {
        long id = reservations.saveAndFlush(
                PointReservation.hold(insertPointLeg(), MEMBER, Money.won(100), NOW)).id();

        for (String status : List.of("held", "Held", "INVALID")) {
            assertViolation(catchThrowable(() -> jdbcTemplate.update(
                    "UPDATE point_reservation SET status = ? WHERE id = ?", status, id)),
                    MYSQL_CHECK_VIOLATED, "chk_point_reservation_status");
        }
        for (PointReservationStatus status : PointReservationStatus.values()) {
            jdbcTemplate.update("UPDATE point_reservation SET status = ? WHERE id = ?", status.name(), id);
            assertThat(reservations.findById(id).orElseThrow().status()).isEqualTo(status);
        }
    }

    @Test
    void lotLockQueryScansMemberIndexInIdOrder() {
        // 만료일 순서를 ID 순서와 반대로 넣어 인덱스 선택이 드러나게 한다
        for (int i = 0; i < 20; i++) {
            lots.saveAndFlush(PointLot.earn(i % 2 == 0 ? MEMBER : MEMBER + 1, "earn-" + i, Money.won(100),
                    LATER.plus(Duration.ofDays(100 - i)), NOW));
        }

        Map<String, Object> plan = explain(PointLotRepository.LOCK_ALL_OF_MEMBER_SQL.replace(":memberId", "?"),
                MEMBER);
        assertThat(plan.get("key")).isEqualTo("idx_point_lot_member_id");
        assertThat(String.valueOf(plan.get("Extra"))).doesNotContain("filesort");

        Map<String, Object> byIds = explain(PointLotRepository.LOCK_BY_IDS_SQL.replace(":ids", "?, ?").replace(":memberId", "?"),
                1L, 2L, MEMBER);
        assertThat(byIds.get("key")).isEqualTo("PRIMARY");
        assertThat(String.valueOf(byIds.get("Extra"))).doesNotContain("filesort");

        List<PointLot> locked = transactions.execute(status -> lots.findAllOfMemberForUpdate(MEMBER));
        assertThat(locked).hasSize(10).extracting(PointLot::id).isSorted();
    }

    private Map<String, Object> explain(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("EXPLAIN FORMAT=TRADITIONAL " + sql, args);
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    @Test
    void repositoriesRoundTripAndInvariantsHold() {
        long legId = insertPointLeg();
        transactions.executeWithoutResult(status -> {
            PointAccount account = PointAccount.open(MEMBER, NOW);
            account.credit(Money.won(10_000), NOW);
            account.reserve(Money.won(5_000), NOW);
            accounts.save(account);
            PointLot lot = PointLot.earn(MEMBER, "earn-1", Money.won(10_000), LATER, NOW);
            lot.reserve(Money.won(5_000));
            lots.save(lot);
            ledger.save(PointLedgerEntry.earn(MEMBER, Money.won(10_000), "earn-1", NOW));
            PointReservation reservation = reservations.save(
                    PointReservation.hold(legId, MEMBER, Money.won(5_000), NOW));
            reservationLots.save(PointReservationLot.of(reservation.id(),
                    new LotAllocation(lot.id(), Money.won(5_000))));
        });

        transactions.executeWithoutResult(status -> {
            assertThat(accounts.findForUpdate(MEMBER).orElseThrow().available()).isEqualTo(Money.won(5_000));
            assertThat(accounts.findForUpdate(MEMBER + 1)).isEmpty();
            PointReservation reservation = reservations.findByLegIdForUpdate(legId).orElseThrow();
            List<PointReservationLot> allocations =
                    reservationLots.findByReservationIdOrderByLotIdAsc(reservation.id());
            assertThat(allocations).extracting(PointReservationLot::amount).containsExactly(Money.won(5_000));
            List<Long> lotIds = allocations.stream().map(PointReservationLot::lotId).toList();
            assertThat(lots.findAllOfMemberByIdInForUpdate(MEMBER, lotIds)).extracting(PointLot::earnRef).containsExactly("earn-1");
            assertThat(lots.findByEarnRef("earn-1")).isPresent();
        });

        PointInvariants.check(jdbcTemplate, MEMBER);
        PointInvariants.Snapshot before = PointInvariants.snapshot(jdbcTemplate, MEMBER);
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER)).isEqualTo(before);

        jdbcTemplate.update("UPDATE point_lot SET reserved = 0 WHERE member_id = ?", MEMBER);
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER)).isNotEqualTo(before);
        assertThatThrownBy(() -> PointInvariants.check(jdbcTemplate, MEMBER)).isInstanceOf(AssertionError.class);
    }
}
