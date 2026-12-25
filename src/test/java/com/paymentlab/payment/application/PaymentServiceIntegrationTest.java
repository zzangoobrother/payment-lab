package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.LegStatus;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestTime;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(OutputCaptureExtension.class)
class PaymentServiceIntegrationTest extends IntegrationTest {

    private static final String ORDER_REF = "O-1001";

    @Autowired
    PaymentService paymentService;
    @Autowired
    PaymentCompletion paymentCompletion;

    @MockitoSpyBean
    PaymentGateway gateway;
    @MockitoSpyBean
    PaymentPreparation preparation;
    @MockitoSpyBean
    RecoveryScheduling recoveryScheduling;
    @Autowired
    PlatformTransactionManager transactionManager;

    private static final Instant TX1_NOW = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant TX2_NOW = Instant.parse("2026-12-16T01:00:07Z");

    /**
     * TX1은 TX1_NOW, TX2는 TX2_NOW를 읽도록 게이트웨이 호출(두 트랜잭션 사이) 직전에 시계를 옮긴다.
     * 앱·Mock 시계가 함께 움직이고 7초는 유효 기한(5분) 안이라 Mock은 그대로 승인한다.
     */
    private void advanceClockBetweenTransactions() {
        doAnswer(invocation -> {
            testTime.advance(Duration.between(TX1_NOW, TX2_NOW));
            return invocation.callRealMethod();
        }).when(gateway).authorize(any());
    }

    private String dbTime(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, String.class, args);
    }

    private static PayCommand command(String key, String orderRef, long amount, String token) {
        return new PayCommand(TestCallers.MEMBER, key, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(amount))), token);
    }

    private long count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Long.class, args);
    }

    private long attemptIdOf(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.id FROM payment_attempt a JOIN payment_leg l ON a.leg_id = l.id
                WHERE l.payment_id = ?""", Long.class, paymentId);
    }

    private String attemptStatusOf(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.status FROM payment_attempt a JOIN payment_leg l ON a.leg_id = l.id
                WHERE l.payment_id = ?""", String.class, paymentId);
    }

    private String paymentStatusOf(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment WHERE id = ?", String.class, paymentId);
    }

    @Test
    void tokenOnlyChangeReplaysPayment() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        PayOutcome first = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token-a"));
        PayOutcome replay = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token-b"));

        assertThat(replay.created()).isFalse();
        assertThat(replay.view().paymentId()).isEqualTo(first.view().paymentId());
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
    }

    @Test
    void duplicateCompletionIsIgnored() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        long paymentId = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token")).view().paymentId();
        long attemptId = attemptIdOf(paymentId);

        paymentCompletion.applyResult(attemptId, new GatewayResult.Approved("A-dup"));
        paymentCompletion.applyResult(attemptId, new GatewayResult.Approved("A-dup"));

        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        assertThat(paymentStatusOf(paymentId)).isEqualTo("PAID");
    }

    @Test
    void duplicateApprovedDoesNotLogExternalValues(CapturedOutput output) {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        long paymentId = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token")).view().paymentId();
        long attemptId = attemptIdOf(paymentId);
        paymentCompletion.applyResult(attemptId, new GatewayResult.Approved("A-first"));
        long entries = count("SELECT COUNT(*) FROM payment_entry");

        paymentCompletion.applyResult(attemptId, new GatewayResult.Approved("SENTINEL-EXT-TX-9f3a\nforged"));

        assertThat(output.getAll()).contains("이미 처리된 Attempt").doesNotContain("SENTINEL-EXT-TX-9f3a");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(entries);
        assertThat(paymentStatusOf(paymentId)).isEqualTo("PAID");
        assertThat(attemptStatusOf(paymentId)).isEqualTo("SUCCEEDED");
    }

    @Test
    void duplicateDeclinedDoesNotLogExternalValues(CapturedOutput output) {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        long paymentId = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token")).view().paymentId();
        long attemptId = attemptIdOf(paymentId);
        // Mock Gateway가 이미 승인했으므로 Attempt는 SUCCEEDED, 결제는 PAID다
        String attemptStatus = attemptStatusOf(paymentId);
        long entries = count("SELECT COUNT(*) FROM payment_entry");

        paymentCompletion.applyResult(attemptId, new GatewayResult.Declined("SENTINEL-DECLINE-7c1b"));

        assertThat(output.getAll()).contains("이미 처리된 Attempt").doesNotContain("SENTINEL-DECLINE-7c1b");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(entries);
        assertThat(paymentStatusOf(paymentId)).isEqualTo("PAID");
        assertThat(attemptStatusOf(paymentId)).isEqualTo(attemptStatus);
    }

    @Test
    void inactiveAttemptCannotComplete() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        // 결제사 호출 없이 TX1만 수행해 PROCESSING 결제와 활성 Attempt를 만든다
        long paymentId = preparation.prepareAndClaim(command("K-1", ORDER_REF, 80_000, "token")).paymentId();
        long legId = jdbcTemplate.queryForObject("SELECT id FROM payment_leg WHERE payment_id = ?",
                Long.class, paymentId);
        long activeAttemptId = attemptIdOf(paymentId);
        // 같은 Leg에 활성이 아닌 SENDING Attempt를 하나 더 만든다
        jdbcTemplate.update("""
                INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id,
                    amount, status, lease_until, version, created_at, updated_at)
                VALUES (?, 'AUTHORIZE', 2, 'A', 'stale-request', 80000, 'SENDING', NOW(6), 0, NOW(6), NOW(6))""",
                legId);
        long staleAttemptId = jdbcTemplate.queryForObject(
                "SELECT id FROM payment_attempt WHERE merchant_request_id = 'stale-request'", Long.class);

        assertThatThrownBy(() -> paymentCompletion.applyResult(staleAttemptId, new GatewayResult.Approved("A-stale")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(paymentStatusOf(paymentId)).isEqualTo("PROCESSING");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE id = ?", String.class, legId))
                .isEqualTo("PROCESSING");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_attempt WHERE id = ?", String.class,
                staleAttemptId)).isEqualTo("SENDING");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_attempt WHERE id = ?", String.class,
                activeAttemptId)).isEqualTo("SENDING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
    }

    private DataIntegrityViolationException idempotencyConflict() {
        return new DataIntegrityViolationException("idempotency conflict", new ConstraintViolationException(
                "duplicate", new SQLException("dup", "23000", 1062),
                "idempotency_request.uk_idempotency_scope_operation_key"));
    }

    @Test
    void idempotencyConflictReturnsExistingPayment() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        PayOutcome first = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));
        doThrow(idempotencyConflict()).when(preparation).prepareAndClaim(any());

        PayOutcome replay = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        verify(preparation).findExisting(any());
        assertThat(replay.created()).isFalse();
        assertThat(replay.view().paymentId()).isEqualTo(first.view().paymentId());
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
    }

    @Test
    void idempotencyConflictWithDifferentPayloadIsRejected() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));
        doThrow(idempotencyConflict()).when(preparation).prepareAndClaim(any());

        assertThatThrownBy(() -> paymentService.pay(command("K-1", ORDER_REF, 70_000, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED));
    }

    @Test
    void idempotencyConflictWithoutRowRethrowsOriginal() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        DataIntegrityViolationException original = idempotencyConflict();
        doThrow(original).when(preparation).prepareAndClaim(any());

        assertThatThrownBy(() -> paymentService.pay(command("K-9", ORDER_REF, 80_000, "token")))
                .isSameAs(original);

        verify(preparation).findExisting(any());
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void failedEntryInsertRollsBackCompletion(CapturedOutput output) {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        testOrders.create("O-1002", Channel.ONLINE, 80_000);
        doReturn(new GatewayResult.Approved("EXT-DUP-SENTINEL-1")).when(gateway).authorize(any());
        paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        // 같은 외부 거래 ID로 두 번째 승인이 오면 source_ref(A:EXT-DUP-SENTINEL-1) 유일 제약에 걸려 TX2가 롤백된다.
        // 계약: 예외를 전파하지 않고 비최종 상태(PROCESSING)를 돌려준다(API는 202)
        PayOutcome outcome = paymentService.pay(command("K-2", "O-1002", 80_000, "token"));
        assertThat(outcome.created()).isTrue();
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PROCESSING);

        long secondPaymentId = jdbcTemplate.queryForObject(
                "SELECT id FROM payment WHERE order_ref = ?", Long.class, "O-1002");
        assertThat(paymentStatusOf(secondPaymentId)).isEqualTo("PROCESSING");
        assertThat(attemptStatusOf(secondPaymentId)).isEqualTo("SENDING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_leg WHERE payment_id = ? AND status = 'PROCESSING'",
                secondPaymentId)).isEqualTo(1);
        // 원장 저장에서 실패해 작업 완료 처리 전에 롤백되므로 작업은 그대로다(작업 변경 롤백은 아래 별도 테스트가 고정)
        assertThat(taskStateOf(secondPaymentId)).isEqualTo("PENDING");
        // 외부 거래 ID는 Hibernate 로그에도 남지 않아야 하고, 진단용 제약 이름은 남아야 한다
        assertThat(output.getAll()).doesNotContain("EXT-DUP-SENTINEL-1").contains("uk_payment_entry_source_ref");
    }

    private static final String TASK_SNAPSHOT_SQL = """
            SELECT CONCAT_WS('|', state, DATE_FORMAT(next_run_at, '%Y-%m-%d %H:%i:%s.%f'), retry_count, version,
                   COALESCE(lease_owner, 'null'), COALESCE(lease_until, 'null'), COALESCE(last_outcome, 'null'))
            FROM recovery_task""";

    /** 바깥 트랜잭션에 TX2를 합류시킨 뒤, 정상 반환 후 바깥에서 롤백시킨다. */
    private void applyThenRollbackOuter(long attemptId, GatewayResult result) {
        TransactionTemplate outer = new TransactionTemplate(transactionManager);
        outer.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThatThrownBy(() -> outer.executeWithoutResult(status -> {
            paymentCompletion.applyResult(attemptId, result);
            throw new IllegalStateException("바깥 트랜잭션 롤백");
        })).isInstanceOf(IllegalStateException.class).hasMessage("바깥 트랜잭션 롤백");
    }

    @Test
    void taskChangeIsRolledBackWithOuterTransactionOnApproved() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        // 결제사 호출 없이 TX1까지만 진행한 SENDING 상태
        long paymentId = preparation.prepareAndClaim(command("K-0", ORDER_REF, 80_000, "token")).paymentId();
        String before = dbTime(TASK_SNAPSHOT_SQL);
        long attemptId = attemptIdOf(paymentId);

        applyThenRollbackOuter(attemptId, new GatewayResult.Approved("A-1"));

        assertThat(paymentStatusOf(paymentId)).isEqualTo("PROCESSING");
        assertThat(attemptStatusOf(paymentId)).isEqualTo("SENDING");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE payment_id = ?",
                String.class, paymentId)).isEqualTo("PROCESSING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertThat(dbTime(TASK_SNAPSHOT_SQL)).isEqualTo(before).startsWith("PENDING|");
    }

    @Test
    void taskChangeIsRolledBackWithOuterTransactionOnUnknown() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        long paymentId = preparation.prepareAndClaim(command("K-0", ORDER_REF, 80_000, "token")).paymentId();
        String before = dbTime(TASK_SNAPSHOT_SQL);
        long attemptId = attemptIdOf(paymentId);
        // 3초 뒤 TX2라면 재예약 시각이 now+5s=8초로 TX1의 10초와 달라져, 변경이 새면 스냅샷에 드러난다
        testTime.advance(Duration.ofSeconds(3));

        applyThenRollbackOuter(attemptId, new GatewayResult.Unknown("timeout"));

        assertThat(paymentStatusOf(paymentId)).isEqualTo("PROCESSING");
        assertThat(attemptStatusOf(paymentId)).isEqualTo("SENDING");
        assertThat(count("SELECT COUNT(*) FROM payment_attempt WHERE next_check_at IS NOT NULL")).isZero();
        assertThat(dbTime(TASK_SNAPSHOT_SQL)).isEqualTo(before).startsWith("PENDING|");
    }

    /** 스텁 호출도 프록시를 거치므로 MANDATORY 전파가 요구하는 트랜잭션 안에서 설정한다. */
    private void stubInsideTransaction(Runnable stubbing) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> stubbing.run());
    }

    @Test
    void realIdempotencyConflictRollsBackAttemptAndTask() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        testOrders.create("O-1002", Channel.ONLINE, 80_000);
        long firstPaymentId = paymentService.pay(command("K-0", ORDER_REF, 80_000, "token")).view().paymentId();
        AtomicLong rowsVisibleInTx1 = new AtomicLong();
        // TX1에서 Attempt와 작업을 저장한 직후(멱등 행 저장 이전)에 다른 요청이 같은 키를 커밋한 상황을 재현한다.
        // 작업 생성 호출이 그 시점이며, 같은 스레드에서 읽으면 TX1 안의 미커밋 행이 보인다
        stubInsideTransaction(() -> doAnswer(invocation -> {
            invocation.callRealMethod();
            rowsVisibleInTx1.set(count("SELECT COUNT(*) FROM payment_attempt")
                    + count("SELECT COUNT(*) FROM recovery_task"));
            // 다른 스레드에서 실행해야 TX1의 트랜잭션에 묶이지 않고 별도 연결로 바로 커밋된다.
            // 제한 시간을 넘기면 예외로 TX1을 롤백시키고, 스레드는 정리 후 종료를 기다린다
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                executor.submit(() -> jdbcTemplate.update("""
                        INSERT INTO idempotency_request (client_scope, operation, idem_key, payload_hash,
                            payment_id, created_at) VALUES ('ONLINE:1', 'CREATE_PAYMENT', 'K-1', ?, ?, NOW(6))""",
                        "0".repeat(64), firstPaymentId)).get(10, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
                executor.awaitTermination(10, TimeUnit.SECONDS);
            }
            return null;
        }).when(recoveryScheduling).scheduleInquiry(anyLong(), eq(RecoveryTask.INQUIRE_AUTHORIZATION), any(), any()));

        assertThatThrownBy(() -> paymentService.pay(command("K-1", "O-1002", 80_000, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED));

        // 두 번째 요청이 실제로 TX1에 진입했고, 그 안에서 Attempt 2건·작업 2건(기존 1 + 신규 1)이 보였다
        verify(preparation, times(2)).prepareAndClaim(any());
        assertThat(rowsVisibleInTx1.get()).isEqualTo(4);
        // 롤백된 TX1이 만든 payment·attempt·작업은 남지 않는다
        assertThat(count("SELECT COUNT(*) FROM payment")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_attempt")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM recovery_task")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM idempotency_request")).isEqualTo(2);
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
    }

    private String mockpgQuery(String sql) {
        try (Connection connection = DriverManager.getConnection(
                "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getFirstMappedPort() + "/mockpg", "root",
                MYSQL.getPassword());
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private String taskStateOf(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT t.state FROM recovery_task t JOIN payment_attempt a ON t.attempt_id = a.id
                JOIN payment_leg l ON a.leg_id = l.id WHERE l.payment_id = ?""", String.class, paymentId);
    }

    @Test
    void prepareCreatesPendingInquiryTaskAtLeaseExpiry() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        long paymentId = preparation.prepareAndClaim(command("K-1", ORDER_REF, 80_000, "token")).paymentId();

        assertThat(count("SELECT COUNT(*) FROM recovery_task")).isEqualTo(1);
        assertThat(taskStateOf(paymentId)).isEqualTo("PENDING");
        assertThat(count("""
                SELECT COUNT(*) FROM recovery_task t JOIN payment_attempt a ON t.attempt_id = a.id
                WHERE t.task_type = 'INQUIRE_AUTHORIZATION' AND t.retry_count = 0
                  AND t.next_run_at = DATE_ADD(a.created_at, INTERVAL 10 SECOND)
                  AND t.next_run_at = a.lease_until AND t.lease_owner IS NULL AND t.lease_until IS NULL"""))
                .isEqualTo(1);
    }

    @Test
    void approvedCompletionMarksTaskDone() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        long paymentId = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token")).view().paymentId();

        assertThat(paymentStatusOf(paymentId)).isEqualTo("PAID");
        assertThat(taskStateOf(paymentId)).isEqualTo("DONE");
    }

    @Test
    void declinedCompletionMarksTaskDone() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        long paymentId = paymentService.pay(command("K-1", ORDER_REF, 80_000, "mock-decline")).view().paymentId();

        assertThat(paymentStatusOf(paymentId)).isEqualTo("FAILED");
        assertThat(taskStateOf(paymentId)).isEqualTo("DONE");
    }

    @Test
    void unknownCompletionPullsTaskForwardFiveSeconds() {
        advanceClockBetweenTransactions();
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        long paymentId = paymentService.pay(command("K-1", ORDER_REF, 80_000, "mock-delay-3000"))
                .view().paymentId();

        assertThat(taskStateOf(paymentId)).isEqualTo("PENDING");
        String fmt = "'%Y-%m-%dT%H:%i:%sZ'";
        assertThat(dbTime("SELECT DATE_FORMAT(t.next_run_at, " + fmt + ") FROM recovery_task t "
                + "JOIN payment_attempt a ON t.attempt_id = a.id JOIN payment_leg l ON a.leg_id = l.id "
                + "WHERE l.payment_id = ?", paymentId)).isEqualTo(TX2_NOW.plusSeconds(5).toString());
        assertThat(count("""
                SELECT COUNT(*) FROM recovery_task t JOIN payment_attempt a ON t.attempt_id = a.id
                JOIN payment_leg l ON a.leg_id = l.id
                WHERE l.payment_id = ? AND t.next_run_at = a.next_check_at AND t.retry_count = 0
                  AND t.lease_owner IS NULL AND t.lease_until IS NULL""", paymentId)).isEqualTo(1);
    }

    /** TX1 뒤 요청 스레드가 지연되는 동안 작업이 PARKED가 된 상황을 만든다(실제 격리 경로는 RecoveryParkingTest가 검증한다). */
    private void parkPendingTaskDuringGatewayCall() {
        doAnswer(invocation -> {
            jdbcTemplate.update("""
                    UPDATE recovery_task SET state = 'PARKED', parked_at = NOW(6), apply_failure_count = 3,
                        last_failure = 'APPLY_ROLLBACK' WHERE state = 'PENDING'""");
            return invocation.callRealMethod();
        }).when(gateway).authorize(any());
    }

    @Test
    void lateTx2SuccessCompletesParkedTask() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        parkPendingTaskDuringGatewayCall();

        PayOutcome outcome = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        // 확정 결과의 응답(201)이고 원장 1건이 남는다
        assertThat(outcome.created()).isTrue();
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        var task = jdbcTemplate.queryForMap("SELECT * FROM recovery_task");
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        // 격리 이력은 남는다
        assertThat(task.get("parked_at")).isNotNull();
        assertThat(task.get("last_failure")).isEqualTo("APPLY_ROLLBACK");
    }

    @Test
    void lateTx2UnknownKeepsParked() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        java.util.concurrent.atomic.AtomicReference<java.util.Map<String, Object>> parked =
                new java.util.concurrent.atomic.AtomicReference<>();
        doAnswer(invocation -> {
            jdbcTemplate.update("""
                    UPDATE recovery_task SET state = 'PARKED', parked_at = NOW(6), apply_failure_count = 3,
                        last_failure = 'APPLY_ROLLBACK' WHERE state = 'PENDING'""");
            parked.set(jdbcTemplate.queryForMap("SELECT * FROM recovery_task"));
            return invocation.callRealMethod();
        }).when(gateway).authorize(any());

        PayOutcome outcome = paymentService.pay(command("K-1", ORDER_REF, 80_000, "mock-delay-3000"));

        // 미확정 응답(202)이고 Attempt는 UNKNOWN + next_check_at, 작업은 PARKED 그대로다
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        long paymentId = outcome.view().paymentId();
        assertThat(attemptStatusOf(paymentId)).isEqualTo("UNKNOWN");
        assertThat(count("""
                SELECT COUNT(*) FROM payment_attempt a JOIN payment_leg l ON a.leg_id = l.id
                WHERE l.payment_id = ? AND a.next_check_at IS NOT NULL""", paymentId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertThat(jdbcTemplate.queryForMap("SELECT * FROM recovery_task")).isEqualTo(parked.get());
        assertThat(parked.get().get("state")).isEqualTo("PARKED");
    }

    private long parkTaskOf(long attemptId) {
        assertThat(jdbcTemplate.update("""
                UPDATE recovery_task SET state = 'PARKED', parked_at = NOW(6), apply_failure_count = 3,
                    last_failure = 'APPLY_ROLLBACK' WHERE attempt_id = ? AND state = 'PENDING'""", attemptId))
                .isEqualTo(1);
        return attemptId;
    }

    /** Payment·Leg·Attempt·작업·원장 행 전체. 무변경 비교용이다. */
    private List<List<java.util.Map<String, Object>>> snapshot() {
        return java.util.stream.Stream.of("payment", "payment_leg", "payment_attempt", "recovery_task",
                        "payment_entry")
                .map(table -> jdbcTemplate.queryForList("SELECT * FROM " + table + " ORDER BY id"))
                .toList();
    }

    private void assertLateTx2OnDoneTaskChangesNothing(boolean unknown) {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        PreparedPayment prepared = preparation.prepareAndClaim(command("K-1", ORDER_REF, 80_000, "token"));
        GatewayResult result = unknown ? new GatewayResult.Unknown("timeout")
                : gateway.authorize(prepared.request());
        // 작업만 DONE이고 Attempt는 SENDING인 예외 상황
        assertThat(jdbcTemplate.update("""
                UPDATE recovery_task SET state = 'DONE'
                WHERE attempt_id = ? AND task_type = ? AND state = 'PENDING'""", prepared.attemptId(),
                RecoveryTask.INQUIRE_AUTHORIZATION)).isEqualTo(1);
        assertThat(attemptStatusOf(prepared.paymentId())).isEqualTo("SENDING");
        var before = snapshot();

        paymentCompletion.applyResult(prepared.attemptId(), result);

        assertThat(snapshot()).isEqualTo(before);
        assertThat(paymentStatusOf(prepared.paymentId())).isEqualTo("PROCESSING");
    }

    @Test
    void lateTx2OnDoneTaskChangesNothing() {
        assertLateTx2OnDoneTaskChangesNothing(false);
    }

    @Test
    void lateUnknownTx2OnDoneTaskChangesNothing() {
        assertLateTx2OnDoneTaskChangesNothing(true);
    }

    @Test
    void lateTx2DeclinedCompletesParkedTask() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        PreparedPayment prepared = preparation.prepareAndClaim(command("K-1", ORDER_REF, 80_000, "mock-decline"));
        GatewayResult result = gateway.authorize(prepared.request());
        assertThat(result).isInstanceOf(GatewayResult.Declined.class);
        parkTaskOf(prepared.attemptId());

        paymentCompletion.applyResult(prepared.attemptId(), result);

        assertThat(paymentStatusOf(prepared.paymentId())).isEqualTo("FAILED");
        assertThat(count("SELECT COUNT(*) FROM payment_leg WHERE status = 'FAILED'")).isEqualTo(1);
        assertThat(attemptStatusOf(prepared.paymentId())).isEqualTo("REJECTED");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        var task = jdbcTemplate.queryForMap("SELECT * FROM recovery_task");
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("parked_at")).isNotNull();
        assertThat(task.get("last_failure")).isEqualTo("APPLY_ROLLBACK");
    }

    @Test
    void requestedAtEqualsStoredCreatedAt() {
        testTime.set(TestTime.BASE_TIME.plusNanos(123_456_789));
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        // 앱 계정은 mockpg를 볼 수 없어 root로 Mock의 저장 값을 읽는다
        String format = "DATE_FORMAT(%s, '%%Y-%%m-%%d %%H:%%i:%%s.%%f')";
        String mockRequestedAt = mockpgQuery(
                "SELECT " + format.formatted("requested_at") + " FROM mock_authorization");
        String storedCreatedAt = dbTime("SELECT " + format.formatted("created_at") + " FROM payment_attempt");
        assertThat(storedCreatedAt).isEqualTo("2026-12-16 01:00:00.123456");
        assertThat(mockRequestedAt).isEqualTo(storedCreatedAt);
    }

    @Test
    void unrelatedConstraintFailurePropagates() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        ConstraintViolationException unrelated = new ConstraintViolationException("duplicate",
                new SQLException("dup", "23000", 1062), "payment_attempt.uk_payment_attempt_provider_request");
        doThrow(new DataIntegrityViolationException("unrelated", unrelated))
                .when(preparation).prepareAndClaim(any());

        assertThatThrownBy(() -> paymentService.pay(command("K-1", ORDER_REF, 80_000, "token")))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("unrelated");

        verify(preparation, never()).findExisting(any());
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void approvedCardPaymentBecomesPaid() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        PayOutcome outcome = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        assertThat(outcome.created()).isTrue();
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(outcome.view().amount()).isEqualTo(Money.won(80_000));
        assertThat(outcome.view().legs()).singleElement().satisfies(leg -> {
            assertThat(leg.method()).isEqualTo(PaymentMethod.CARD);
            assertThat(leg.status()).isEqualTo(LegStatus.APPROVED);
        });
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT source_ref FROM payment_entry", String.class))
                .startsWith("A:A-");
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
    }

    @Test
    void declinedCardPaymentBecomesFailed() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        PayOutcome outcome = paymentService.pay(command("K-1", ORDER_REF, 80_000, "mock-decline"));

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(outcome.view().legs()).singleElement()
                .satisfies(leg -> assertThat(leg.status()).isEqualTo(LegStatus.FAILED));
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
    }

    @Test
    void unknownWhenGatewayResponseTimesOut() {
        advanceClockBetweenTransactions();
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        PayOutcome outcome = paymentService.pay(command("K-1", ORDER_REF, 80_000, "mock-delay-3000"));

        long paymentId = outcome.view().paymentId();
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(attemptStatusOf(paymentId)).isEqualTo("UNKNOWN");
        assertThat(count("""
                SELECT COUNT(*) FROM payment_attempt a JOIN payment_leg l ON a.leg_id = l.id
                WHERE l.payment_id = ? AND a.next_check_at IS NOT NULL""", paymentId)).isEqualTo(1);
        assertThat(dbTime("SELECT DATE_FORMAT(a.next_check_at, '%Y-%m-%dT%H:%i:%sZ') FROM payment_attempt a "
                + "JOIN payment_leg l ON a.leg_id = l.id WHERE l.payment_id = ?", paymentId))
                .isEqualTo(TX2_NOW.plusSeconds(5).toString());
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        // 결제사는 승인했지만 우리는 미확정으로 남긴다
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
    }

    @Test
    void sameKeySamePayloadReturnsExistingPayment() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        PayOutcome first = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));
        PayOutcome second = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        assertThat(second.created()).isFalse();
        assertThat(second.view().paymentId()).isEqualTo(first.view().paymentId());
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentPayloadIsRejected() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        assertThatThrownBy(() -> paymentService.pay(command("K-1", ORDER_REF, 70_000, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED));
    }

    @Test
    void amountMismatchCreatesNothing() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        assertThatThrownBy(() -> paymentService.pay(command("K-1", ORDER_REF, 70_000, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.AMOUNT_MISMATCH));

        assertThat(count("SELECT COUNT(*) FROM payment")).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void pointOnlyWithoutAccountIsInsufficientPoints() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        PayCommand pointOnly = new PayCommand(TestCallers.MEMBER, "K-1", ORDER_REF, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.POINT, Money.won(80_000))), null);

        assertThatThrownBy(() -> paymentService.pay(pointOnly))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code().name()).isEqualTo("INSUFFICIENT_POINTS"));

        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(count("SELECT COUNT(*) FROM payment")).isZero();
    }

    @Test
    void unknownOrderIsRejected() {
        assertThatThrownBy(() -> paymentService.pay(command("K-1", "O-NONE", 80_000, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.ORDER_NOT_FOUND));
    }

    @Test
    void newPaymentAllowedAfterFailedPayment() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        PayOutcome failed = paymentService.pay(command("K-1", ORDER_REF, 80_000, "mock-decline"));

        PayOutcome retried = paymentService.pay(command("K-2", ORDER_REF, 80_000, "token"));

        assertThat(failed.view().status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(retried.created()).isTrue();
        assertThat(retried.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(retried.view().paymentId()).isNotEqualTo(failed.view().paymentId());
    }

    @Test
    void newPaymentRejectedAfterPaid() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        assertThatThrownBy(() -> paymentService.pay(command("K-2", ORDER_REF, 80_000, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.ORDER_ALREADY_HAS_ACTIVE_PAYMENT));
    }

    @Test
    void newPaymentRejectedWhileUnknown() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        PayOutcome unknown = paymentService.pay(command("K-1", ORDER_REF, 80_000, "mock-delay-3000"));

        assertThat(unknown.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThatThrownBy(() -> paymentService.pay(command("K-2", ORDER_REF, 80_000, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.ORDER_ALREADY_HAS_ACTIVE_PAYMENT));
    }

    @Test
    void gatewayIsCalledOutsideTransaction() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        AtomicBoolean transactionActive = new AtomicBoolean(true);
        doAnswer(invocation -> {
            transactionActive.set(TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.callRealMethod();
        }).when(gateway).authorize(any());

        paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"));

        assertThat(transactionActive).isFalse();
        verify(gateway).authorize(any());
    }

    @Test
    void payInsideCallerTransactionIsRejected() {
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);
        TransactionTemplate template = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> template.executeWithoutResult(
                status -> paymentService.pay(command("K-1", ORDER_REF, 80_000, "token"))))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(count("SELECT COUNT(*) FROM payment")).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
    }

    @Test
    void completionUsesSingleTimestampForAllChanges() {
        advanceClockBetweenTransactions();
        testOrders.create(ORDER_REF, Channel.ONLINE, 80_000);

        long paymentId = paymentService.pay(command("K-1", ORDER_REF, 80_000, "token")).view().paymentId();

        String fmt = "'%Y-%m-%dT%H:%i:%sZ'";
        String expected = TX2_NOW.toString();
        assertThat(dbTime("SELECT DATE_FORMAT(updated_at, " + fmt + ") FROM payment WHERE id = ?", paymentId))
                .isEqualTo(expected);
        assertThat(dbTime("SELECT DATE_FORMAT(a.updated_at, " + fmt + ") FROM payment_attempt a "
                + "JOIN payment_leg l ON a.leg_id = l.id WHERE l.payment_id = ?", paymentId)).isEqualTo(expected);
        assertThat(dbTime("SELECT DATE_FORMAT(created_at, " + fmt + ") FROM payment_entry")).isEqualTo(expected);
        assertThat(dbTime("SELECT DATE_FORMAT(created_at, " + fmt + ") FROM payment WHERE id = ?", paymentId))
                .isEqualTo(TX1_NOW.toString());
    }
}
