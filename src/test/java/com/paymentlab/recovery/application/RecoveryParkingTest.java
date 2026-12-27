package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.RecoveryScenarios;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongPredicate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 반영 실패 재예약과 PARKED 격리(설계 5.6). 반영 실패는 앱 쪽 결함(롤백, 불변식 위반, 조회 예외, 유형 불일치)만 센다.
 * 결제사 미확정과 정상 경합은 실패가 아니다.
 */
@ExtendWith(OutputCaptureExtension.class)
class RecoveryParkingTest extends RecoveryScenarios {

    private static final String OWNER = "worker-a";
    private static final String FMT = "'%Y-%m-%dT%H:%i:%sZ'";
    private static final String PARK_WARN = "복구 작업을 격리했습니다";

    @Autowired
    RecoveryWorker worker;
    @Autowired
    RecoveryApplier recoveryApplier;
    @Autowired
    AuthorizationInquiryHandler authorizationHandler;
    @Autowired
    PaymentCompletion paymentCompletion;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    List<RecoveryHandler<?>> handlers;
    @Autowired
    RecoveryProperties properties;

    private String nextRunAt(long attemptId) {
        return jdbcTemplate.queryForObject(
                "SELECT DATE_FORMAT(next_run_at, " + FMT + ") FROM recovery_task WHERE attempt_id = ?",
                String.class, attemptId);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    /** 조건에 맞는 Attempt의 승인 반영만 롤백시킨다. approve는 MANDATORY 프록시라 스텁 등록도 트랜잭션 안에서 한다. */
    private void failApproveFor(LongPredicate attemptFilter) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doAnswer(invocation -> {
            long attemptId = ((PaymentAttempt) invocation.getArgument(2)).id();
            if (attemptFilter.test(attemptId)) {
                throw new IllegalStateException("apply-boom");
            }
            return invocation.callRealMethod();
        }).when(applier).approve(any(), any(), any(), any(), any()));
    }

    /** 결제사에 승인이 남아 있어 조회는 Approved를 돌려주고 반영만 계속 실패하는 SENDING 결제. */
    private Sending approvedAtGatewayWithFailingApply(String orderRef) {
        Sending s = prepareSending(orderRef, "token");
        authorizeAtGateway(s);
        return s;
    }

    private Instant runAtNextDue(long attemptId) {
        testTime.set(Instant.parse(nextRunAt(attemptId)));
        worker.runOnce(OWNER);
        return testTime.now();
    }

    private void assertFailureRecorded(long attemptId, int count, String failure) {
        Map<String, Object> task = taskRow(attemptId);
        assertThat(task.get("apply_failure_count")).isEqualTo(count);
        assertThat(task.get("last_failure")).isEqualTo(failure);
    }

    @Test
    void rollbackIsRescheduledWithBackoff() {
        Sending s = approvedAtGatewayWithFailingApply("O-1");
        failApproveFor(id -> true);
        testTime.advance(Duration.ofSeconds(10));
        Instant first = testTime.now();

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertFailureRecorded(s.attemptId(), 1, "APPLY_ROLLBACK");
        // 첫 실패는 5초 뒤다(15초가 아니다)
        assertThat(nextRunAt(s.attemptId())).isEqualTo(first.plusSeconds(5).toString());
        assertThat(task.get("lease_owner")).isNull();
        assertThat(task.get("lease_until")).isNull();
        assertThat(task.get("retry_count")).isEqualTo(0);

        Instant second = runAtNextDue(s.attemptId());

        assertFailureRecorded(s.attemptId(), 2, "APPLY_ROLLBACK");
        assertThat(nextRunAt(s.attemptId())).isEqualTo(second.plusSeconds(15).toString());
        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(0);
    }

    @Test
    void threeRollbacksPark(CapturedOutput output) {
        Sending s = approvedAtGatewayWithFailingApply("O-1");
        failApproveFor(id -> true);
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);
        runAtNextDue(s.attemptId());
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PENDING");
        runAtNextDue(s.attemptId());

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PARKED");
        assertThat(task.get("parked_at")).isNotNull();
        assertFailureRecorded(s.attemptId(), 3, "APPLY_ROLLBACK");
        assertThat(task.get("lease_owner")).isNull();
        assertThat(countOccurrences(output.getAll(), PARK_WARN)).isEqualTo(1);
        String warnLine = output.getAll().lines().filter(l -> l.contains(PARK_WARN)).findFirst().orElseThrow();
        assertThat(warnLine).contains("taskId=" + task.get("id"), "taskType=INQUIRE_AUTHORIZATION",
                "paymentId=" + s.paymentId(), "attemptId=" + s.attemptId(), "lastFailure=APPLY_ROLLBACK");

        // 격리된 작업은 더 선점되지 않는다
        testTime.advance(Duration.ofHours(1));
        assertThat(worker.runOnce(OWNER)).isZero();
        verify(gateway, times(3)).inquire(any());
        assertThat(countOccurrences(output.getAll(), PARK_WARN)).isEqualTo(1);
    }

    @Test
    void parkedTaskDoesNotBlockOthers() {
        Sending a = approvedAtGatewayWithFailingApply("O-A");
        Sending b = approvedAtGatewayWithFailingApply("O-B");
        failApproveFor(id -> id == a.attemptId());
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);
        runAtNextDue(a.attemptId());
        runAtNextDue(a.attemptId());

        assertThat(taskRow(a.attemptId()).get("state")).isEqualTo("PARKED");
        assertThat(paymentStatus(b.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(b.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(paymentStatus(a.paymentId())).isEqualTo("PROCESSING");
    }

    @Test
    void invariantViolationCountsAsFailure() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        // 작업은 PENDING인데 Attempt가 이미 확정된 비정상 상태
        jdbcTemplate.update("UPDATE payment_attempt SET status = 'SUCCEEDED' WHERE id = ?", s.attemptId());
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);
        runAtNextDue(s.attemptId());
        runAtNextDue(s.attemptId());

        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PARKED");
        assertFailureRecorded(s.attemptId(), 3, "ATTEMPT_RESOLVED");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
        assertThat(legStatus(s.paymentId())).isEqualTo("PROCESSING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SUCCEEDED");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
    }

    @Test
    void operationMismatchAtApplyIsRecorded() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();
        InquiryResult result = authorizationHandler.inquire(claimed);
        assertThat(result).isInstanceOf(InquiryResult.Approved.class);
        // 조회 뒤 반영 직전에 Attempt operation만 바뀐다. 선점 version·owner는 그대로다
        jdbcTemplate.update("UPDATE payment_attempt SET operation = 'CANCEL' WHERE id = ?", s.attemptId());
        Map<String, Object> before = taskRow(s.attemptId());

        Optional<ApplyFailure> failure = authorizationHandler.apply(claimed, result);

        assertThat(failure).contains(ApplyFailure.TASK_OPERATION_MISMATCH);
        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
        assertThat(legStatus(s.paymentId())).isEqualTo("PROCESSING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();

        failureRecorder.record(claimed, failure.orElseThrow());

        assertFailureRecorded(s.attemptId(), 1, "TASK_OPERATION_MISMATCH");
    }

    @Test
    void taskTypeMismatchAtApplyIsRecorded() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();
        InquiryResult result = authorizationHandler.inquire(claimed);
        // 선점 뒤 작업 유형만 바뀐다
        jdbcTemplate.update("UPDATE recovery_task SET task_type = 'INQUIRE_CANCELLATION' WHERE attempt_id = ?",
                s.attemptId());

        Optional<ApplyFailure> failure = authorizationHandler.apply(claimed, result);

        assertThat(failure).contains(ApplyFailure.TASK_OPERATION_MISMATCH);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
    }

    @Test
    void operationMismatchSkipsInquiry() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        // 승인 Attempt에 취소 조회 작업이 붙은 잘못된 조합
        jdbcTemplate.update("UPDATE recovery_task SET task_type = 'INQUIRE_CANCELLATION' WHERE attempt_id = ?",
                s.attemptId());
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);
        runAtNextDue(s.attemptId());
        runAtNextDue(s.attemptId());

        verify(gateway, never()).inquire(any());
        verify(gateway, never()).inquireCancellation(any());
        assertThat(mockGateway.stats().inquireCalls()).isZero();
        assertThat(mockGateway.stats().cancelInquireCalls()).isZero();
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PARKED");
        assertFailureRecorded(s.attemptId(), 3, "TASK_OPERATION_MISMATCH");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
    }

    @Test
    void unknownTaskTypeCountsAsFailure(CapturedOutput output) {
        Sending a = prepareSending("O-A", "token");
        Sending b = prepareSending("O-B", "token");
        authorizeAtGateway(a);
        authorizeAtGateway(b);
        // 먼저 선점될 A만 알 수 없는 유형이다. B는 정상이다
        jdbcTemplate.update("UPDATE recovery_task SET task_type = 'BOGUS' WHERE attempt_id = ?", a.attemptId());
        testTime.advance(Duration.ofSeconds(10));
        Instant first = testTime.now();

        int claimed = worker.runOnce(OWNER);

        // 한 실행에서 A를 다시 선점하지 않고 B를 처리한다
        assertThat(claimed).isEqualTo(2);
        ArgumentCaptor<InquiryRequest> inquiries = ArgumentCaptor.forClass(InquiryRequest.class);
        verify(gateway, times(1)).inquire(inquiries.capture());
        assertThat(inquiries.getValue().merchantRequestId()).isEqualTo(b.prepared().request().merchantRequestId());
        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(1);
        assertThat(paymentStatus(b.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(b.attemptId()).get("state")).isEqualTo("DONE");
        // A: 조회·반영 없음, 실패 기록과 백오프 재예약
        assertThat(paymentStatus(a.paymentId())).isEqualTo("PROCESSING");
        assertThat(legStatus(a.paymentId())).isEqualTo("PROCESSING");
        assertThat(attemptStatus(a.attemptId())).isEqualTo("SENDING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        assertFailureRecorded(a.attemptId(), 1, "UNKNOWN_TASK_TYPE");
        assertThat(nextRunAt(a.attemptId())).isEqualTo(first.plusSeconds(5).toString());
        assertThat(taskRow(a.attemptId()).get("lease_owner")).isNull();

        runAtNextDue(a.attemptId());
        runAtNextDue(a.attemptId());

        assertThat(taskRow(a.attemptId()).get("state")).isEqualTo("PARKED");
        assertFailureRecorded(a.attemptId(), 3, "UNKNOWN_TASK_TYPE");
        assertThat(countOccurrences(output.getAll(), PARK_WARN)).isEqualTo(1);
        assertThat(output.getAll()).contains("taskType=BOGUS");
    }

    @Test
    void inquiryExceptionCountsAsFailure(CapturedOutput output) {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        doThrow(new IllegalStateException("inquiry-boom-sentinel")).when(gateway).inquire(any());

        worker.runOnce(OWNER);

        assertFailureRecorded(s.attemptId(), 1, "INQUIRY_EXCEPTION");
        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(0);
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PENDING");
        assertThat(output.getAll()).doesNotContain("inquiry-boom-sentinel");
    }

    @Test
    void normalRaceIsNotFailure() {
        Sending s = prepareSending("O-1", "token");
        GatewayResult approved = authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        // 워커의 조회가 끝나기 전에 TX2가 먼저 확정한다
        doAnswer(invocation -> {
            paymentCompletion.applyResult(s.attemptId(), approved);
            return invocation.callRealMethod();
        }).when(gateway).inquire(any());

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("last_failure")).isNull();
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
    }

    @Test
    void lateUnknownRaceIsNotFailure() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        // 선점 뒤 늦은 TX2 Unknown이 작업 version을 올린다
        doAnswer(invocation -> {
            paymentCompletion.applyResult(s.attemptId(), new GatewayResult.Unknown("timeout"));
            return invocation.callRealMethod();
        }).when(gateway).inquire(any());

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("last_failure")).isNull();
        assertThat(paymentStatus(s.paymentId())).isEqualTo("UNKNOWN");
    }

    @Test
    void gatewayUnresolvedIsNeverParked() {
        Sending s = prepareSending("O-1", "token");
        stubInquiry(new InquiryResult.Failed("timeout"));
        testTime.advance(Duration.ofSeconds(10));
        worker.runOnce(OWNER);
        for (int i = 1; i < 10; i++) {
            runAtNextDue(s.attemptId());
        }

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("retry_count")).isEqualTo(10);
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("last_failure")).isNull();
        assertThat(task.get("parked_at")).isNull();
        assertThat(task.get("last_outcome")).isEqualTo("INQUIRY_FAILED");
    }

    @Test
    void failureCountResetsOnCommittedApply() {
        Sending s = prepareSending("O-1", "token");
        failApproveFor(id -> true);
        stubInquiry(new InquiryResult.Approved("EXT-RESET", Money.won(AMOUNT)));
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);
        runAtNextDue(s.attemptId());
        assertThat(taskRow(s.attemptId()).get("apply_failure_count")).isEqualTo(2);

        // 결제사 미확정 재예약이 커밋되면 연속 실패가 끊긴다
        stubInquiry(new InquiryResult.NotFound());
        runAtNextDue(s.attemptId());
        Map<String, Object> afterUnresolved = taskRow(s.attemptId());
        assertThat(afterUnresolved.get("apply_failure_count")).isEqualTo(0);
        assertThat(afterUnresolved.get("retry_count")).isEqualTo(1);

        stubInquiry(new InquiryResult.Approved("EXT-RESET", Money.won(AMOUNT)));
        runAtNextDue(s.attemptId());

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("apply_failure_count")).isEqualTo(1);
    }

    @Test
    void recorderAfterTx2DoesNothing(CapturedOutput output) throws Exception {
        Sending s = prepareSending("O-1", "token");
        GatewayResult approved = authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        // 워커 반영만 한 번 롤백된다. TX2의 승인 반영은 정상이다
        AtomicBoolean failed = new AtomicBoolean();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doAnswer(invocation -> {
            if (failed.compareAndSet(false, true)) {
                throw new IllegalStateException("apply-boom");
            }
            return invocation.callRealMethod();
        }).when(applier).approve(any(), any(), any(), any(), any()));
        // 기록기가 열린 뒤 작업 행을 잠그기 전에 TX2가 확정 커밋된다. 기록기 트랜잭션에 합류하지 않도록 다른 스레드에서 실행한다
        ExecutorService tx2Thread = Executors.newSingleThreadExecutor();
        try {
            doAnswer(invocation -> {
                tx2Thread.submit(() -> paymentCompletion.applyResult(s.attemptId(), approved))
                        .get(20, TimeUnit.SECONDS);
                return invocation.callRealMethod();
            }).when(failureRecorder).record(any(), any());

            worker.runOnce(OWNER);
        } finally {
            tx2Thread.shutdownNow();
        }

        verify(failureRecorder).record(any(), any());
        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("DONE");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("last_failure")).isNull();
        assertThat(task.get("parked_at")).isNull();
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain(PARK_WARN);
    }

    @Test
    void recorderAfterTx2UnknownLeavesTheTaskPendingUntouched(CapturedOutput output) throws Exception {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        // 워커 반영만 한 번 롤백된다
        AtomicBoolean failed = new AtomicBoolean();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doAnswer(invocation -> {
            if (failed.compareAndSet(false, true)) {
                throw new IllegalStateException("apply-boom");
            }
            return invocation.callRealMethod();
        }).when(applier).approve(any(), any(), any(), any(), any()));
        // 기록기가 작업 행을 잠그기 전에 TX2가 미확정(Unknown)을 커밋한다. 작업은 PENDING으로 남지만
        // version이 올라가고 lease가 비워진다. PENDING 검사만으로는 기록기를 막지 못하고 version·owner 검사가 막아야 한다
        ExecutorService tx2Thread = Executors.newSingleThreadExecutor();
        Instant tx2Time = testTime.now();
        try {
            doAnswer(invocation -> {
                tx2Thread.submit(() -> paymentCompletion.applyResult(s.attemptId(),
                        new GatewayResult.Unknown("timeout"))).get(20, TimeUnit.SECONDS);
                return invocation.callRealMethod();
            }).when(failureRecorder).record(any(), any());

            worker.runOnce(OWNER);
        } finally {
            tx2Thread.shutdownNow();
        }

        verify(failureRecorder).record(any(), any());
        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("last_failure")).isNull();
        assertThat(task.get("parked_at")).isNull();
        assertThat(task.get("lease_owner")).isNull();
        assertThat(task.get("lease_until")).isNull();
        // next_run_at은 TX2가 정한 값(첫 확인 5초 뒤)이고 기록기의 백오프로 덮이지 않았다
        assertThat(nextRunAt(s.attemptId())).isEqualTo(tx2Time.plusSeconds(5).toString());
        assertThat(output.getAll()).doesNotContain(PARK_WARN);
    }

    @Test
    void recorderFailureFallsBackToLeaseExpiry(CapturedOutput output) {
        Sending s = approvedAtGatewayWithFailingApply("O-1");
        // 첫 반영과 첫 기록에만 실패를 주입한다. 이후에는 두 장애 모두 해제된다
        AtomicBoolean applyFailed = new AtomicBoolean();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doAnswer(invocation -> {
            if (applyFailed.compareAndSet(false, true)) {
                throw new IllegalStateException("apply-boom");
            }
            return invocation.callRealMethod();
        }).when(applier).approve(any(), any(), any(), any(), any()));
        doThrow(new IllegalStateException("recorder-boom")).doCallRealMethod()
                .when(failureRecorder).record(any(), any());
        testTime.advance(Duration.ofSeconds(10));

        int claimed = worker.runOnce(OWNER);

        // 기록기가 실패해도 작업자는 계속 돌고, 작업은 선점된 채 남는다(2a 동작)
        assertThat(claimed).isEqualTo(1);
        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("apply_failure_count")).isEqualTo(0);
        assertThat(task.get("last_failure")).isNull();
        assertThat(task.get("lease_owner")).isEqualTo(OWNER);
        assertThat(countOccurrences(output.getAll(), "복구 실패 기록 실패: taskId=" + task.get("id"))).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain("recorder-boom");

        // 만료 판정은 엄격한 부등식이라 lease_until 시각에는 선점되지 않는다
        Instant leaseUntil = ((java.time.LocalDateTime) task.get("lease_until")).toInstant(java.time.ZoneOffset.UTC);
        testTime.set(leaseUntil);
        assertThat(worker.runOnce(OWNER)).isZero();

        // lease_until을 지나면 재선점되어 반영이 성공한다
        testTime.set(leaseUntil.plusSeconds(1));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        Map<String, Object> done = taskRow(s.attemptId());
        assertThat(done.get("state")).isEqualTo("DONE");
        assertThat(done.get("lease_owner")).isNull();
        assertThat(done.get("lease_until")).isNull();
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE'")).isEqualTo(1);
    }

    @Test
    void approvalParkedStateKeepsProcessingSending() {
        // TX2가 누락된 SENDING 결제의 반영이 계속 롤백된다
        Sending s = approvedAtGatewayWithFailingApply("O-1");
        failApproveFor(id -> true);
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);
        runAtNextDue(s.attemptId());
        runAtNextDue(s.attemptId());

        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PARKED");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
        assertThat(legStatus(s.paymentId())).isEqualTo("PROCESSING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        // 같은 주문의 새 결제는 계속 막힌다
        assertThatThrownBy(() -> paymentService.pay(command("K-NEW", "O-1", AMOUNT, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.ORDER_ALREADY_HAS_ACTIVE_PAYMENT));
    }

    @Test
    void singleTaskPerRunIsFairAfterFailure() {
        Sending a = approvedAtGatewayWithFailingApply("O-A");
        Sending b = approvedAtGatewayWithFailingApply("O-B");
        failApproveFor(id -> id == a.attemptId());
        testTime.advance(Duration.ofSeconds(10));
        RecoveryProperties one = new RecoveryProperties(properties.enabled(), properties.pollInterval(), 1,
                properties.taskLease(), properties.alertAfter(), properties.maxApplyFailures(), properties.probeInterval());
        RecoveryWorker singleWorker = new RecoveryWorker(claimer, handlers, one, failureRecorder,
                new ClaimMetrics(new SimpleMeterRegistry(), providerCircuits), testTime.clock());

        // 첫 실행: 가장 오래된 A가 선점돼 실패하고 5초 뒤로 재예약된다
        assertThat(singleWorker.runOnce(OWNER)).isEqualTo(1);
        assertThat(paymentStatus(b.paymentId())).isEqualTo("PROCESSING");
        assertFailureRecorded(a.attemptId(), 1, "APPLY_ROLLBACK");

        // 둘째 실행 전에 A의 lease가 만료되도록 시계를 옮긴다. 기록기가 A를 5초 뒤로 재예약했다면 A의 next_run_at이
        // B보다 늦어 B가 먼저 선점된다. 재예약이 없으면 A가 더 오래된 next_run_at으로 다시 선점되어 B는 처리되지 않는다
        testTime.advance(properties.taskLease().plusSeconds(1));
        assertThat(singleWorker.runOnce(OWNER)).isEqualTo(1);

        assertThat(paymentStatus(b.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(b.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(paymentStatus(a.paymentId())).isEqualTo("PROCESSING");
    }
}
