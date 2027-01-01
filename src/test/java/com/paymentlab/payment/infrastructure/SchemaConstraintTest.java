package com.paymentlab.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static com.paymentlab.support.ConstraintViolations.MYSQL_DUPLICATE_ENTRY;
import static com.paymentlab.support.ConstraintViolations.MYSQL_FK_CHILD_ROW;
import static com.paymentlab.support.ConstraintViolations.assertViolation;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.order.OrderStub;
import com.paymentlab.order.OrderStubRepository;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentEntry;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.idempotency.IdempotencyRequest;
import com.paymentlab.shared.idempotency.IdempotencyRequestRepository;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class SchemaConstraintTest extends IntegrationTest {

    private static final Money AMOUNT = Money.won(1_000);
    private static final int MYSQL_ER_CHECK_CONSTRAINT_VIOLATED = 3819;

    @Autowired
    OrderStubRepository orderRepository;
    @Autowired
    PaymentRepository paymentRepository;
    @Autowired
    PaymentLegRepository legRepository;
    @Autowired
    PaymentAttemptRepository attemptRepository;
    @Autowired
    PaymentEntryRepository entryRepository;
    @Autowired
    IdempotencyRequestRepository idempotencyRepository;
    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void unknownAttemptRequiresNextCheckAt() {
        long legId = savedLeg("O-1").id();
        String insert = "INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id,"
                + " amount, status, next_check_at, version, created_at, updated_at)"
                + " VALUES (?, 'AUTHORIZE', 1, 'A', ?, 1000, 'UNKNOWN', ?, 0, NOW(6), NOW(6))";

        // 도메인 가드를 우회해 네이티브 SQL로 넣어도 DB CHECK가 막아야 한다
        // Spring은 CHECK 위반(MySQL 3819)을 범주화하지 않으므로 원인 SQLException의 에러 코드로 확인한다
        assertThatThrownBy(() -> jdbcTemplate.update(insert, legId, "M-1", null))
                .isInstanceOf(UncategorizedSQLException.class)
                .hasRootCauseInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode())
                        .isEqualTo(MYSQL_ER_CHECK_CONSTRAINT_VIOLATED));

        // 같은 형태라도 next_check_at이 있으면 들어간다 (CHECK만이 원인임을 확인)
        assertThat(jdbcTemplate.update(insert, legId, "M-1", java.sql.Timestamp.from(Instant.now()))).isEqualTo(1);
    }

    @Test
    void duplicateSourceRefIsRejected() {
        PaymentAttempt first = succeededAttempt("O-1", "A", "M-1", "TX-1");
        PaymentAttempt second = succeededAttempt("O-2", "A", "M-2", "TX-1");
        assertThat(second.sourceRef()).isEqualTo(first.sourceRef());

        entryRepository.saveAndFlush(PaymentEntry.authorized(first, Instant.now()));

        assertThatThrownBy(() -> entryRepository.saveAndFlush(PaymentEntry.authorized(second, Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_DUPLICATE_ENTRY, "uk_payment_entry_source_ref"));
        assertThat(entryRepository.count()).isEqualTo(1);
    }

    @Test
    void duplicateIdempotencyKeyIsRejected() {
        long onlinePaymentId = savedPaymentId("O-1");
        long posPaymentId = savedPaymentId("O-2");
        idempotencyRepository.saveAndFlush(idempotency("ONLINE", "PAY", "KEY-1", onlinePaymentId));

        assertThatThrownBy(() -> idempotencyRepository.saveAndFlush(
                idempotency("ONLINE", "PAY", "KEY-1", onlinePaymentId)))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_DUPLICATE_ENTRY, "uk_idempotency_scope_operation_key"));
        // operation 또는 client_scope가 다르면 같은 키도 허용된다 (제약이 3개 컬럼 복합 키임을 확인)
        idempotencyRepository.saveAndFlush(idempotency("ONLINE", "REFUND", "KEY-1", onlinePaymentId));
        idempotencyRepository.saveAndFlush(idempotency("POS", "PAY", "KEY-1", posPaymentId));

        assertThat(idempotencyRepository.count()).isEqualTo(3);
        assertThat(idempotencyRepository.findByClientScopeAndOperationAndIdemKey("ONLINE", "PAY", "KEY-1")).get()
                .extracting(IdempotencyRequest::paymentId).isEqualTo(onlinePaymentId);
        assertThat(idempotencyRepository.findByClientScopeAndOperationAndIdemKey("POS", "PAY", "KEY-1")).get()
                .extracting(IdempotencyRequest::paymentId).isEqualTo(posPaymentId);
    }

    @Test
    void identifiersAreCaseSensitive() {
        // 주문 참조: 같은 채널에서 대소문자만 다른 두 주문
        testOrders.create("O-ABC", Channel.ONLINE, 1_000);
        testOrders.create("O-abc", Channel.ONLINE, 1_000);
        assertThat(storedOrderRef("O-ABC")).isEqualTo("O-ABC");
        assertThat(storedOrderRef("O-abc")).isEqualTo("O-abc");

        // 멱등성 키
        long paymentId = savedPaymentId("O-PAY");
        idempotencyRepository.saveAndFlush(idempotency("ONLINE", "PAY", "ABC", paymentId));
        idempotencyRepository.saveAndFlush(idempotency("ONLINE", "PAY", "abc", paymentId));
        assertThat(idempotencyRepository.findByClientScopeAndOperationAndIdemKey("ONLINE", "PAY", "ABC")).isPresent();
        assertThat(idempotencyRepository.findByClientScopeAndOperationAndIdemKey("ONLINE", "PAY", "abc")).isPresent();
        assertThat(idempotencyRepository.count()).isEqualTo(2);

        // 가맹점 요청 ID, 외부 거래 ID, 원장 참조
        PaymentAttempt upper = succeededAttempt("O-1", "A", "M-ABC", "TX-1");
        PaymentAttempt lower = succeededAttempt("O-2", "A", "M-abc", "tx-1");
        PaymentEntry upperEntry = entryRepository.saveAndFlush(PaymentEntry.authorized(upper, Instant.now()));
        PaymentEntry lowerEntry = entryRepository.saveAndFlush(PaymentEntry.authorized(lower, Instant.now()));
        assertThat(upperEntry.sourceRef()).isEqualTo("A:TX-1");
        assertThat(lowerEntry.sourceRef()).isEqualTo("A:tx-1");
        assertThat(entryRepository.count()).isEqualTo(2);
        assertThat(attemptRepository.findById(upper.id())).get()
                .satisfies(a -> {
                    assertThat(a.merchantRequestId()).isEqualTo("M-ABC");
                    assertThat(a.extTxId()).isEqualTo("TX-1");
                });
        assertThat(attemptRepository.findById(lower.id())).get()
                .satisfies(a -> {
                    assertThat(a.merchantRequestId()).isEqualTo("M-abc");
                    assertThat(a.extTxId()).isEqualTo("tx-1");
                });

        // PK 재조회는 정렬 규칙과 무관하게 원문을 돌려주므로, WHERE 비교가 대소문자를 구분하는지 SQL로 직접 확인한다
        assertCountOne("SELECT COUNT(*) FROM orders WHERE channel = 'ONLINE' AND order_ref = ?", "O-ABC");
        assertCountOne("SELECT COUNT(*) FROM orders WHERE channel = 'ONLINE' AND order_ref = ?", "O-abc");
        assertCountOne("SELECT COUNT(*) FROM idempotency_request"
                + " WHERE client_scope = 'ONLINE' AND operation = 'PAY' AND idem_key = ?", "ABC");
        assertCountOne("SELECT COUNT(*) FROM idempotency_request"
                + " WHERE client_scope = 'ONLINE' AND operation = 'PAY' AND idem_key = ?", "abc");
        assertCountOne("SELECT COUNT(*) FROM payment_attempt WHERE provider = 'A' AND merchant_request_id = ?",
                "M-ABC");
        assertCountOne("SELECT COUNT(*) FROM payment_attempt WHERE provider = 'A' AND merchant_request_id = ?",
                "M-abc");
        assertCountOne("SELECT COUNT(*) FROM payment_attempt WHERE provider = 'A' AND ext_tx_id = ?", "TX-1");
        assertCountOne("SELECT COUNT(*) FROM payment_attempt WHERE provider = 'A' AND ext_tx_id = ?", "tx-1");
        assertCountOne("SELECT COUNT(*) FROM payment_entry WHERE source_ref = ?", "A:TX-1");
        assertCountOne("SELECT COUNT(*) FROM payment_entry WHERE source_ref = ?", "A:tx-1");
    }

    @Test
    void duplicateOrderRefPerChannelIsRejected() {
        testOrders.create("O-1", Channel.ONLINE, 1_000);

        assertThatThrownBy(() -> testOrders.create("O-1", Channel.ONLINE, 2_000))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_DUPLICATE_ENTRY, "uk_orders_channel_order_ref"));
        // 다른 채널이면 같은 주문 참조도 허용된다
        testOrders.create("O-1", Channel.POS, 1_000);
    }

    @Test
    void entryAttemptForeignKeyIsEnforced() {
        long legId = savedLeg("O-1").id();
        String insert = "INSERT INTO payment_entry (leg_id, attempt_id, action, amount, source_ref, created_at)"
                + " VALUES (?, ?, 'AUTHORIZE', 1000, ?, NOW(6))";
        long missingAttemptId = 999_999L;

        // 존재하지 않는 attempt_id는 FK가 막는다 (Spring은 1452를 DataIntegrityViolationException으로 매핑한다)
        assertThatThrownBy(() -> jdbcTemplate.update(insert, legId, missingAttemptId, "A:TX-FK"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_FK_CHILD_ROW, "fk_payment_entry_attempt"));
        assertThat(entryRepository.count()).isZero();

        // attempt_id가 NULL이면 허용된다 (스키마 검증용이며 카드 승인 원장은 팩토리가 Attempt를 요구한다)
        assertThat(jdbcTemplate.update(insert, legId, null, "A:TX-NULL")).isEqualTo(1);
        assertThat(entryRepository.countByLegId(legId)).isEqualTo(1);
    }

    @Test
    void idempotencyRowWithUnknownPaymentIsRejected() {
        String insert = "INSERT INTO idempotency_request (client_scope, operation, idem_key, payload_hash,"
                + " payment_id, created_at) VALUES ('ONLINE', 'CREATE_PAYMENT', 'K-FK', ?, ?, NOW(6))";

        assertThatThrownBy(() -> jdbcTemplate.update(insert, "0".repeat(64), 999_999L))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_FK_CHILD_ROW, "fk_idempotency_request_payment"));
        assertThat(idempotencyRepository.count()).isZero();
    }

    @Test
    void orderActivePaymentMustExist() {
        testOrders.create("O-1", Channel.ONLINE, 1_000);
        String update = "UPDATE orders SET active_payment_id = ? WHERE order_ref = 'O-1'";

        assertThatThrownBy(() -> jdbcTemplate.update(update, 999_999L))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_FK_CHILD_ROW, "fk_orders_active_payment"));

        // 존재하는 결제는 가리킬 수 있다
        assertThat(jdbcTemplate.update(update, savedPaymentId("O-1"))).isEqualTo(1);
    }

    @Test
    void findForUpdateLocksOrderRow() throws Exception {
        long orderId = testOrders.create("O-LOCK", Channel.ONLINE, 1_000).id();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        CountDownLatch aLocked = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch bStarted = new CountDownLatch(1);
        AtomicBoolean aAboutToCommit = new AtomicBoolean(false);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = executor.submit(() -> tx.executeWithoutResult(status -> {
                orderRepository.findForUpdateById(orderId).orElseThrow();
                // 실제 DB 커밋 직전에 표시한다. B가 반환했다면 이 표시는 이미 되어 있어야 한다.
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        aAboutToCommit.set(true);
                    }
                });
                aLocked.countDown();
                await(releaseA);
            }));
            assertThat(aLocked.await(30, TimeUnit.SECONDS)).isTrue();

            // B가 반환할 때 A의 커밋 직전 표시가 이미 있었는지 기록한다
            Future<Boolean> b = executor.submit(() -> tx.execute(status -> {
                bStarted.countDown();
                orderRepository.findForUpdateById(orderId).orElseThrow();
                return aAboutToCommit.get();
            }));
            assertThat(bStarted.await(30, TimeUnit.SECONDS)).isTrue();
            waitUntilLockWaitObserved();
            assertThat(b.isDone()).as("A가 잠금을 쥔 동안 B는 반환하면 안 된다").isFalse();

            releaseA.countDown();
            a.get(30, TimeUnit.SECONDS);
            assertThat(b.get(30, TimeUnit.SECONDS)).as("B는 A가 커밋을 시작한 뒤에만 반환해야 한다").isTrue();
        } finally {
            releaseA.countDown();
            executor.shutdownNow();
        }
    }

    /** MySQL이 실제로 행 잠금 대기를 보고할 때까지 기다린다. 고정 sleep이 아니라 상태 폴링이다. */
    private void waitUntilLockWaitObserved() throws InterruptedException {
        // performance_schema 조회에는 권한이 필요하므로 root 계정으로 별도 연결한다
        JdbcTemplate rootJdbc = new JdbcTemplate(
                new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            Integer waits = rootJdbc.queryForObject(
                    "SELECT COUNT(*) FROM performance_schema.data_lock_waits", Integer.class);
            if (waits != null && waits > 0) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("B의 잠금 대기가 관측되지 않았다");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch 대기 시간 초과");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** (channel, orderRef)로 소유자를 찾아 그 주문의 저장된 주문 참조를 돌려준다. */
    private String storedOrderRef(String orderRef) {
        return orderRepository.findOwner(Channel.ONLINE, orderRef)
                .flatMap(owner -> orderRepository.findById(owner.orderId()))
                .map(OrderStub::orderRef)
                .orElse(null);
    }

    private void assertCountOne(String sql, String value) {
        assertThat(jdbcTemplate.queryForObject(sql, Integer.class, value)).as("%s [%s]", sql, value).isEqualTo(1);
    }

    private IdempotencyRequest idempotency(String scope, String operation, String key, long paymentId) {
        return IdempotencyRequest.of(scope, operation, key, "0".repeat(64), paymentId, Instant.now());
    }

    private long savedPaymentId(String orderRef) {
        return paymentRepository.save(Payment.start(orderRef, Channel.ONLINE, 1L, AMOUNT,
                List.of(new LegSpec(PaymentMethod.CARD, AMOUNT)), "GENERAL", Instant.now())).id();
    }

    private PaymentLeg savedLeg(String orderRef) {
        Payment payment = paymentRepository.save(Payment.start(orderRef, Channel.ONLINE, 1L, AMOUNT,
                List.of(new LegSpec(PaymentMethod.CARD, AMOUNT)), "GENERAL", Instant.now()));
        return legRepository.save(PaymentLeg.start(payment.id(), PaymentMethod.CARD, AMOUNT));
    }

    /** Payment, Leg, SUCCEEDED Attempt를 저장해 돌려준다. 원장 참조는 provider와 extTxId에서 파생된다. */
    private PaymentAttempt succeededAttempt(String orderRef, String provider, String merchantRequestId,
            String extTxId) {
        PaymentLeg leg = savedLeg(orderRef);
        PaymentAttempt attempt = attemptRepository.save(
                PaymentAttempt.authorizeSending(leg.id(), 1, provider, merchantRequestId, AMOUNT, "2026-12-20.1",
                        Instant.now()));
        attempt.markSucceeded(extTxId, Instant.now());
        return attemptRepository.saveAndFlush(attempt);
    }

    /** 저장된 Leg에 SUCCEEDED 취소 Attempt를 저장한다. */
    private PaymentAttempt succeededCancelAttempt(PaymentLeg leg, String merchantRequestId, String extTxId) {
        PaymentAttempt attempt = attemptRepository.save(
                PaymentAttempt.cancelSending(leg.id(), 2, "A", merchantRequestId, AMOUNT, Instant.now()));
        attempt.markSucceeded(extTxId, Instant.now());
        return attemptRepository.saveAndFlush(attempt);
    }

    @Test
    void colonInExtTxIdDoesNotCollide() {
        // 승인 extTxId "CANCEL:cx-1"(→ "A:CANCEL:cx-1")과 취소 extTxId "cx-1"(→ "CANCEL:A:cx-1")은 서로 다른 Leg에서 모두 저장된다
        PaymentAttempt authorize = succeededAttempt("O-1", "A", "M-1", "CANCEL:cx-1");
        PaymentLeg cancelLeg = savedLeg("O-2");
        PaymentAttempt cancel = succeededCancelAttempt(cancelLeg, "M-C1", "cx-1");
        assertThat(authorize.sourceRef()).isEqualTo("A:CANCEL:cx-1");
        assertThat(cancel.sourceRef()).isEqualTo("CANCEL:A:cx-1");

        entryRepository.saveAndFlush(PaymentEntry.authorized(authorize, Instant.now()));
        entryRepository.saveAndFlush(PaymentEntry.canceled(cancel, null, Instant.now()));
        assertThat(entryRepository.count()).isEqualTo(2);

        // 같은 취소 sourceRef를 다른 Leg에서 다시 저장하면 uk_payment_entry_source_ref 위반
        PaymentLeg otherLeg = savedLeg("O-3");
        PaymentAttempt duplicate = succeededCancelAttempt(otherLeg, "M-C2", "cx-1");
        assertThat(duplicate.sourceRef()).isEqualTo(cancel.sourceRef());
        assertThatThrownBy(() -> entryRepository.saveAndFlush(PaymentEntry.canceled(duplicate, null, Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_DUPLICATE_ENTRY, "uk_payment_entry_source_ref"));
        assertThat(entryRepository.count()).isEqualTo(2);
    }

    // 아래는 설계 5.1 "DB가 막는 것"(C-13). 코드를 거치지 않고 SQL로 만들어 DB가 거부하는지 본다

    @Test
    void canceledAmountCannotLeaveLegAmount() {
        long legId = savedLeg("O-1").id();
        String update = "UPDATE payment_leg SET canceled_amount = ? WHERE id = ?";

        assertCheckViolation("chk_payment_leg_canceled_amount", () -> jdbcTemplate.update(update, 1_001, legId));
        assertCheckViolation("chk_payment_leg_canceled_amount", () -> jdbcTemplate.update(update, -1, legId));
        assertThat(jdbcTemplate.update(update, 1_000, legId)).isEqualTo(1);
    }

    @Test
    void onlyOneCancelInProgressPerPayment() {
        long paymentId = savedPaymentId("O-1");
        long first = insertCancel(paymentId, "IN_PROGRESS");

        assertDuplicate("uk_payment_cancel_open", () -> insertCancel(paymentId, "IN_PROGRESS"));
        // 끝난 취소는 몇 건이든 들어가고, 끝나면 다음 취소를 시작할 수 있다
        insertCancel(paymentId, "REJECTED");
        insertCancel(paymentId, "NOT_PROCESSED");
        jdbcTemplate.update("UPDATE payment_cancel SET status = 'COMPLETED', completed_at = NOW(6) WHERE id = ?",
                first);
        insertCancel(paymentId, "IN_PROGRESS");
    }

    @Test
    void cancelStatusCompletedAtAndAmountsAreConsistent() {
        long paymentId = savedPaymentId("O-1");
        String insert = "INSERT INTO payment_cancel (payment_id, card_amount, point_amount, status, created_at,"
                + " completed_at) VALUES (?, ?, ?, ?, NOW(6), ?)";
        java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now());

        assertCheckViolation("chk_payment_cancel_amounts",
                () -> jdbcTemplate.update(insert, paymentId, 0, 0, "COMPLETED", now));
        assertCheckViolation("chk_payment_cancel_amounts",
                () -> jdbcTemplate.update(insert, paymentId, -1, 2, "COMPLETED", now));
        assertCheckViolation("chk_payment_cancel_status",
                () -> jdbcTemplate.update(insert, paymentId, 1, 0, "completed", now));
        assertCheckViolation("chk_payment_cancel_completed_at",
                () -> jdbcTemplate.update(insert, paymentId, 1, 0, "COMPLETED", null));
        assertCheckViolation("chk_payment_cancel_completed_at",
                () -> jdbcTemplate.update(insert, paymentId, 1, 0, "IN_PROGRESS", now));
    }

    @Test
    void oneAttemptBelongsToOneCancel() {
        PaymentAttempt attempt = succeededAttempt("O-1", "A", "M-1", "TX-1");
        long paymentId = savedPaymentId("O-2");
        String update = "UPDATE payment_cancel SET attempt_id = ? WHERE id = ?";
        jdbcTemplate.update(update, attempt.id(), insertCancel(paymentId, "REJECTED"));
        long second = insertCancel(paymentId, "REJECTED");

        assertDuplicate("uk_payment_cancel_attempt", () -> jdbcTemplate.update(update, attempt.id(), second));
    }

    @Test
    void lineCanBeCompletedOnlyOnce() {
        long paymentId = savedPaymentId("O-1");
        long quoteId = insertQuote(paymentId);
        long lineA = insertQuoteLine(quoteId, "A");
        long lineB = insertQuoteLine(quoteId, "B");
        long first = insertCancel(paymentId, "COMPLETED");
        long second = insertCancel(paymentId, "COMPLETED");
        String insert = "INSERT INTO payment_cancel_item (cancel_id, quote_line_id, completed_line_id)"
                + " VALUES (?, ?, ?)";
        jdbcTemplate.update(insert, first, lineA, lineA);

        assertDuplicate("uk_payment_cancel_item_completed", () -> jdbcTemplate.update(insert, second, lineA, lineA));
        assertDuplicate("uk_payment_cancel_item_line", () -> jdbcTemplate.update(insert, first, lineA, null));
        assertCheckViolation("chk_payment_cancel_item_completed",
                () -> jdbcTemplate.update(insert, second, lineA, lineB));
        // 완료 표시가 없으면 같은 품목이 다른 취소 건에 다시 들어갈 수 있다
        jdbcTemplate.update(insert, second, lineA, null);
    }

    @Test
    void oneEntryPerCancel() {
        PaymentLeg leg = savedLeg("O-1");
        long cancelId = insertCancel(leg.paymentId(), "COMPLETED");
        long otherCancelId = insertCancel(leg.paymentId(), "COMPLETED");
        insertEntry(leg.id(), "CANCEL", cancelId, "S-1");

        assertDuplicate("uk_payment_entry_leg_action_cancel",
                () -> insertEntry(leg.id(), "CANCEL", cancelId, "S-2"));
        // 취소 건이 다르면 같은 Leg에 취소 원장이 더 들어간다
        insertEntry(leg.id(), "CANCEL", otherCancelId, "S-3");
    }

    @Test
    void onlyOneCompensationEntryPerLeg() {
        long legId = savedLeg("O-1").id();
        insertEntry(legId, "CANCEL", null, "S-1");

        assertDuplicate("uk_payment_entry_leg_action_cancel", () -> insertEntry(legId, "CANCEL", null, "S-2"));
    }

    @Test
    void authorizationEntryCannotBelongToCancel() {
        PaymentLeg leg = savedLeg("O-1");
        long cancelId = insertCancel(leg.paymentId(), "COMPLETED");

        assertCheckViolation("chk_payment_entry_authorize_cancel",
                () -> insertEntry(leg.id(), "AUTHORIZE", cancelId, "S-1"));
        insertEntry(leg.id(), "AUTHORIZE", null, "S-2");
    }

    @Test
    void onePointRestorePerCancelAndLot() {
        PaymentLeg leg = savedLeg("O-1");
        long cancelId = insertCancel(leg.paymentId(), "COMPLETED");
        long reservationLotId = insertReservationLot(leg.id());
        String insert = "INSERT INTO point_restore_lot (cancel_id, reservation_lot_id, amount) VALUES (?, ?, ?)";

        assertCheckViolation("chk_point_restore_lot_amount",
                () -> jdbcTemplate.update(insert, cancelId, reservationLotId, 0));
        jdbcTemplate.update(insert, cancelId, reservationLotId, 10);
        assertDuplicate("uk_point_restore_lot", () -> jdbcTemplate.update(insert, cancelId, reservationLotId, 10));

        String ledger = "INSERT INTO point_ledger (member_id, action, delta, ref_type, ref_id, created_at)"
                + " VALUES (1, 'RESTORE', 10, 'CANCEL', ?, NOW(6))";
        jdbcTemplate.update(ledger, String.valueOf(cancelId));
        assertDuplicate("uk_point_ledger_ref_action", () -> jdbcTemplate.update(ledger, String.valueOf(cancelId)));
    }

    @Test
    void restoredAmountCannotLeaveReservedAmount() {
        long reservationLotId = insertReservationLot(savedLeg("O-1").id());
        String update = "UPDATE point_reservation_lot SET restored_amount = ? WHERE id = ?";

        assertCheckViolation("chk_point_reservation_lot_restored",
                () -> jdbcTemplate.update(update, 101, reservationLotId));
        assertCheckViolation("chk_point_reservation_lot_restored",
                () -> jdbcTemplate.update(update, -1, reservationLotId));
        assertThat(jdbcTemplate.update(update, 100, reservationLotId)).isEqualTo(1);
    }

    @Test
    void orderItemAndQuoteRowsAreGuarded() {
        long orderId = testOrders.create("O-1", Channel.ONLINE, 1_000).id();
        String item = "INSERT INTO order_item (order_id, item_ref, list_amount, product_discount) VALUES (?, ?, ?, ?)";
        jdbcTemplate.update(item, orderId, "A", 100, 100);
        jdbcTemplate.update(item, orderId, "a", 100, 0);
        assertDuplicate("uk_order_item_ref", () -> jdbcTemplate.update(item, orderId, "A", 100, 0));
        assertCheckViolation("chk_order_item_list_amount", () -> jdbcTemplate.update(item, orderId, "B", 0, 0));
        assertCheckViolation("chk_order_item_product_discount", () -> jdbcTemplate.update(item, orderId, "B", 100, 101));
        assertCheckViolation("chk_order_item_product_discount", () -> jdbcTemplate.update(item, orderId, "B", 100, -1));
        assertCheckViolation("chk_orders_coupon_discount",
                () -> jdbcTemplate.update("UPDATE orders SET coupon_discount = -1 WHERE id = ?", orderId));

        long paymentId = savedPaymentId("O-2");
        long quoteId = insertQuote(paymentId);
        assertDuplicate("uk_payment_quote_payment", () -> insertQuote(paymentId));

        insertQuoteLine(quoteId, "A");
        insertQuoteLine(quoteId, "a");
        assertDuplicate("uk_payment_quote_line_ref", () -> insertQuoteLine(quoteId, "A"));
        String line = "INSERT INTO payment_quote_line (quote_id, item_ref, list_amount, product_discount,"
                + " coupon_discount, point_amount, card_amount) VALUES (?, 'B', ?, ?, ?, ?, ?)";
        // 합이 맞지 않는 줄과, 합은 맞지만 음수가 있는 줄
        assertCheckViolation("chk_payment_quote_line_amounts",
                () -> jdbcTemplate.update(line, quoteId, 100, 10, 10, 10, 69));
        assertCheckViolation("chk_payment_quote_line_amounts",
                () -> jdbcTemplate.update(line, quoteId, 100, 0, 0, -1, 101));
    }

    @Test
    void authorizationIsFoundAmongSeveralCancelEntries() {
        PaymentLeg leg = savedLeg("O-1");
        insertEntry(leg.id(), "AUTHORIZE", null, "S-1");
        insertEntry(leg.id(), "CANCEL", insertCancel(leg.paymentId(), "COMPLETED"), "S-2");
        insertEntry(leg.id(), "CANCEL", insertCancel(leg.paymentId(), "COMPLETED"), "S-3");

        assertThat(entryRepository.findAuthorization(leg.id())).get().satisfies(entry -> {
            assertThat(entry.sourceRef()).isEqualTo("S-1");
            assertThat(entry.cancelId()).isNull();
        });
    }

    // 아래는 V16의 제약(Phase 6c 설계 5.4)

    @Test
    void orderRegistrationIdIsUnique() {
        OrderStub first = testOrders.create("O-1", Channel.ONLINE, 1_000);
        OrderStub second = testOrders.create("O-2", Channel.ONLINE, 1_000);
        String registrationId = testOrders.register(first);

        assertDuplicate("uk_orders_registration", () -> jdbcTemplate.update(
                "UPDATE orders SET registration_id = ? WHERE id = ?", registrationId, second.id()));
        // 등록하지 않은 주문은 몇 건이든 있을 수 있다
        testOrders.create("O-3", Channel.ONLINE, 1_000);
    }

    @Test
    void outboxEventIdSequenceAndCancelAreUnique() {
        long paymentId = savedPaymentId("O-1");
        long otherPaymentId = savedPaymentId("O-2");
        long cancelId = insertCancel(paymentId, "COMPLETED");
        String eventId = UUID.randomUUID().toString();
        insertOutbox(eventId, paymentId, 1, "PAYMENT_PAID", null, "PENDING", null);
        insertOutbox(newEventId(), paymentId, 2, "PAYMENT_CANCELED", cancelId, "PENDING", null);

        assertDuplicate("uk_outbox_event_id",
                () -> insertOutbox(eventId, otherPaymentId, 1, "PAYMENT_PAID", null, "PENDING", null));
        assertDuplicate("uk_outbox_event_sequence",
                () -> insertOutbox(newEventId(), paymentId, 1, "PAYMENT_PAID", null, "PENDING", null));
        assertDuplicate("uk_outbox_event_cancel",
                () -> insertOutbox(newEventId(), paymentId, 3, "PAYMENT_CANCELED", cancelId, "PENDING", null));
    }

    @Test
    void outboxEventTypeSequenceAndCancelAreConsistent() {
        long paymentId = savedPaymentId("O-1");
        long cancelId = insertCancel(paymentId, "COMPLETED");

        assertCheckViolation("chk_outbox_event_type",
                () -> insertOutbox(newEventId(), paymentId, 2, "PAYMENT_FAILED", null, "PENDING", null));
        assertCheckViolation("chk_outbox_event_type",
                () -> insertOutbox(newEventId(), paymentId, 2, "payment_paid", null, "PENDING", null));
        // 순번 1의 취소, 순번 2의 결제 완료, 0 이하의 순번
        assertCheckViolation("chk_outbox_event_sequence",
                () -> insertOutbox(newEventId(), paymentId, 1, "PAYMENT_CANCELED", cancelId, "PENDING", null));
        assertCheckViolation("chk_outbox_event_sequence",
                () -> insertOutbox(newEventId(), paymentId, 2, "PAYMENT_PAID", null, "PENDING", null));
        assertCheckViolation("chk_outbox_event_sequence",
                () -> insertOutbox(newEventId(), paymentId, 0, "PAYMENT_CANCELED", cancelId, "PENDING", null));
        // 취소 건은 취소 이벤트에만, 그리고 반드시 있다
        assertCheckViolation("chk_outbox_event_cancel",
                () -> insertOutbox(newEventId(), paymentId, 1, "PAYMENT_PAID", cancelId, "PENDING", null));
        assertCheckViolation("chk_outbox_event_cancel",
                () -> insertOutbox(newEventId(), paymentId, 2, "PAYMENT_CANCELED", null, "PENDING", null));
    }

    @Test
    void outboxEventStateAndSentAtAreConsistent() {
        long paymentId = savedPaymentId("O-1");
        java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now());

        assertCheckViolation("chk_outbox_event_state",
                () -> insertOutbox(newEventId(), paymentId, 1, "PAYMENT_PAID", null, "FAILED", null));
        assertCheckViolation("chk_outbox_event_state",
                () -> insertOutbox(newEventId(), paymentId, 1, "PAYMENT_PAID", null, "pending", null));
        assertCheckViolation("chk_outbox_event_sent_at",
                () -> insertOutbox(newEventId(), paymentId, 1, "PAYMENT_PAID", null, "SENT", null));
        assertCheckViolation("chk_outbox_event_sent_at",
                () -> insertOutbox(newEventId(), paymentId, 1, "PAYMENT_PAID", null, "PENDING", now));
        assertCheckViolation("chk_outbox_event_sent_at",
                () -> insertOutbox(newEventId(), paymentId, 1, "PAYMENT_PAID", null, "PARKED", now));
        insertOutbox(newEventId(), paymentId, 1, "PAYMENT_PAID", null, "SENT", now);
    }

    @Test
    void outboxEventMustReferToExistingPaymentAndCancel() {
        long paymentId = savedPaymentId("O-1");

        assertForeignKey("fk_outbox_event_payment",
                () -> insertOutbox(newEventId(), 999_999L, 1, "PAYMENT_PAID", null, "PENDING", null));
        assertForeignKey("fk_outbox_event_cancel",
                () -> insertOutbox(newEventId(), paymentId, 2, "PAYMENT_CANCELED", 999_999L, "PENDING", null));
    }

    private static String newEventId() {
        return UUID.randomUUID().toString();
    }

    private void insertOutbox(String eventId, long paymentId, int sequence, String eventType, Long cancelId,
            String state, java.sql.Timestamp sentAt) {
        jdbcTemplate.update("INSERT INTO outbox_event (event_id, payment_id, sequence, event_type, cancel_id,"
                + " payload, state, attempt_count, next_attempt_at, created_at, sent_at)"
                + " VALUES (?, ?, ?, ?, ?, '{}', ?, 0, NOW(6), NOW(6), ?)",
                eventId, paymentId, sequence, eventType, cancelId, state, sentAt);
    }

    private void assertForeignKey(String constraint, ThrowingCallable insert) {
        assertThatThrownBy(insert)
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_FK_CHILD_ROW, constraint));
    }

    private void assertCheckViolation(String constraint, ThrowingCallable insert) {
        assertThatThrownBy(insert)
                .satisfies(e -> assertViolation(e, MYSQL_ER_CHECK_CONSTRAINT_VIOLATED, constraint));
    }

    private void assertDuplicate(String constraint, ThrowingCallable insert) {
        assertThatThrownBy(insert)
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(e -> assertViolation(e, MYSQL_DUPLICATE_ENTRY, constraint));
    }

    private long insertCancel(long paymentId, String status) {
        jdbcTemplate.update("INSERT INTO payment_cancel (payment_id, card_amount, point_amount, status, created_at,"
                + " completed_at) VALUES (?, 100, 0, ?, NOW(6), IF(? = 'IN_PROGRESS', NULL, NOW(6)))",
                paymentId, status, status);
        return maxId("payment_cancel");
    }

    private long insertQuote(long paymentId) {
        jdbcTemplate.update("INSERT INTO payment_quote (payment_id, coupon_discount, created_at)"
                + " VALUES (?, 0, NOW(6))", paymentId);
        return maxId("payment_quote");
    }

    private long insertQuoteLine(long quoteId, String itemRef) {
        jdbcTemplate.update("INSERT INTO payment_quote_line (quote_id, item_ref, list_amount, product_discount,"
                + " coupon_discount, point_amount, card_amount) VALUES (?, ?, 100, 10, 10, 10, 70)", quoteId, itemRef);
        return maxId("payment_quote_line");
    }

    private void insertEntry(long legId, String action, Long cancelId, String sourceRef) {
        jdbcTemplate.update("INSERT INTO payment_entry (leg_id, action, amount, source_ref, cancel_id, created_at)"
                + " VALUES (?, ?, 100, ?, ?, NOW(6))", legId, action, sourceRef, cancelId);
    }

    /** 예약 금액 100의 예약 적립분 하나. */
    private long insertReservationLot(long legId) {
        jdbcTemplate.update("INSERT INTO point_lot (member_id, earn_ref, earned_amount, remaining, reserved,"
                + " expires_at, created_at) VALUES (1, 'earn-1', 100, 100, 0, NOW(6), NOW(6))");
        jdbcTemplate.update("INSERT INTO point_reservation (leg_id, member_id, amount, status, expires_at, version,"
                + " created_at, updated_at) VALUES (?, 1, 100, 'CONFIRMED', NOW(6), 0, NOW(6), NOW(6))", legId);
        jdbcTemplate.update("INSERT INTO point_reservation_lot (reservation_id, lot_id, amount) VALUES (?, ?, 100)",
                maxId("point_reservation"), maxId("point_lot"));
        return maxId("point_reservation_lot");
    }

    private long maxId(String table) {
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM " + table, Long.class);
    }
}
