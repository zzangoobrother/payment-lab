package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class RecoveryWorkerTest extends RecoveryScenarios {

    private static final String OWNER = "worker-a";
    private static final String FMT = "'%Y-%m-%dT%H:%i:%sZ'";

    @Autowired
    RecoveryWorker worker;
    @Autowired
    RecoveryClaimer claimer;
    @Autowired
    RecoveryApplier recoveryApplier;
    @Autowired
    PaymentCompletion paymentCompletion;
    @Autowired
    PaymentService paymentService;

    private String nextRunAt(long attemptId) {
        return jdbcTemplate.queryForObject(
                "SELECT DATE_FORMAT(next_run_at, " + FMT + ") FROM recovery_task WHERE attempt_id = ?",
                String.class, attemptId);
    }

    private String nextCheckAt(long attemptId) {
        return jdbcTemplate.queryForObject(
                "SELECT DATE_FORMAT(next_check_at, " + FMT + ") FROM payment_attempt WHERE id = ?",
                String.class, attemptId);
    }

    private void assertNewPaymentRejected(String orderRef) {
        assertThatThrownBy(() -> paymentService.pay(command("K-NEW", orderRef, AMOUNT, "token")))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.ORDER_ALREADY_HAS_ACTIVE_PAYMENT));
    }

    @Test
    void sendingAfterLeaseIsResolvedToPaid() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));

        int processed = worker.runOnce(OWNER);

        assertThat(processed).isEqualTo(1);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(legStatus(s.paymentId())).isEqualTo("APPROVED");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SUCCEEDED");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(1);
    }

    @Test
    void declinedInquiryFailsWithEvidence() {
        Sending s = prepareSending("O-1", "mock-decline");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));

        worker.runOnce(OWNER);

        assertThat(paymentStatus(s.paymentId())).isEqualTo("FAILED");
        assertThat(legStatus(s.paymentId())).isEqualTo("FAILED");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("REJECTED");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
    }

    @Test
    void windowedNotFoundFinalBecomesNotSentAndFailed() {
        Sending s = prepareSending("O-1", "token");
        // 결제사 호출 없이 유효 기한(5분)이 지난다
        testTime.advance(Duration.ofMinutes(6));

        worker.runOnce(OWNER);

        assertThat(paymentStatus(s.paymentId())).isEqualTo("FAILED");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("NOT_SENT");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        // 같은 주문의 새 결제는 허용된다
        assertThat(paymentService.pay(command("K-NEW", "O-1", AMOUNT, "token")).created()).isTrue();
    }

    @Test
    void notFoundWithinWindowStaysUnknown() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        Instant now = testTime.now();

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("retry_count")).isEqualTo(1);
        assertThat(task.get("last_outcome")).isEqualTo("NOT_FOUND");
        assertThat(task.get("lease_owner")).isNull();
        assertThat(nextRunAt(s.attemptId())).isEqualTo(now.plusSeconds(15).toString());
        assertThat(nextCheckAt(s.attemptId())).isEqualTo(nextRunAt(s.attemptId()));
        assertThat(paymentStatus(s.paymentId())).isEqualTo("UNKNOWN");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
    }

    @Test
    void inquiryFailureStaysUnknown() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        Instant now = testTime.now();
        stubInquiry(new InquiryResult.Failed("timeout"));

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("retry_count")).isEqualTo(1);
        assertThat(task.get("last_outcome")).isEqualTo("INQUIRY_FAILED");
        assertThat(nextRunAt(s.attemptId())).isEqualTo(now.plusSeconds(15).toString());
        assertThat(paymentStatus(s.paymentId())).isEqualTo("UNKNOWN");
    }

    @Test
    void pendingInquiryStaysUnknown() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        stubInquiry(new InquiryResult.Pending());

        worker.runOnce(OWNER);

        assertThat(taskRow(s.attemptId()).get("last_outcome")).isEqualTo("PENDING");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("UNKNOWN");
    }

    @Test
    void claimedVersionMatchesCommittedDatabaseVersion() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));

        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();

        assertThat(claimed.alert()).isEmpty();
        assertThat(claimed.version()).isEqualTo(((Number) taskRow(s.attemptId()).get("version")).longValue());
        assertThat(claimed.version()).isEqualTo(1L);
    }

    @Test
    void claimedVersionMatchesCommittedDatabaseVersionWithAlert() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofMinutes(31));

        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();

        assertThat(claimed.alert()).isPresent();
        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("alerted_at")).isNotNull();
        assertThat(claimed.version()).isEqualTo(((Number) task.get("version")).longValue());
    }

    @Test
    void firstClaimCanApplyResultWithoutReclaim() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();

        recoveryApplier.apply(claimed, gateway.inquire(claimed.request()));

        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
    }

    @Test
    void legacyNotFoundFinalStaysUnknown() {
        Sending s = prepareSending("O-1", "token");
        jdbcTemplate.update("UPDATE payment_attempt SET gateway_contract = 'LEGACY' WHERE id = ?", s.attemptId());
        testTime.advance(Duration.ofMinutes(6));

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("last_outcome")).isEqualTo("LEGACY_NOT_FOUND_FINAL");
        assertThat(task.get("retry_count")).isEqualTo(1);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("UNKNOWN");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertNewPaymentRejected("O-1");
    }

    static List<InquiryResult> mismatchedResults() {
        return List.of(
                new InquiryResult.Approved("EXT-SENTINEL-77", Money.won(79_123)),
                new InquiryResult.Declined("DECLINE-SENTINEL-88", Money.won(79_123)));
    }

    @ParameterizedTest
    @MethodSource("mismatchedResults")
    void amountMismatchStaysUnknown(InquiryResult result, CapturedOutput output) {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        stubInquiry(result);

        worker.runOnce(OWNER);

        Map<String, Object> task = taskRow(s.attemptId());
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("last_outcome")).isEqualTo("AMOUNT_MISMATCH");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("UNKNOWN");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertNewPaymentRejected("O-1");
        assertThat(countOccurrences(output.getAll(), "조회 금액 불일치")).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain("79123", "79,123", "EXT-SENTINEL-77", "DECLINE-SENTINEL-88");

        // 같은 결과가 반복돼도 WARN은 더 늘지 않는다
        testTime.advance(Duration.ofSeconds(15));
        worker.runOnce(OWNER);

        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(2);
        assertThat(countOccurrences(output.getAll(), "조회 금액 불일치")).isEqualTo(1);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    @Test
    void staleWorkerResultIsDiscarded() {
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        // A의 lease(30s)가 만료된다
        testTime.advance(Duration.ofSeconds(31));
        ClaimedTask b = claimer.claimNext("worker-b").orElseThrow();
        recoveryApplier.apply(b, gateway.inquire(b.request()));
        Map<String, Object> before = taskRow(s.attemptId());

        recoveryApplier.apply(a, new InquiryResult.NotFound());

        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(before.get("state")).isEqualTo("DONE");
        assertThat(before.get("retry_count")).isEqualTo(0);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
    }

    @Test
    void lateUnknownInvalidatesClaimAndAllowsEarlyReclaim() {
        Instant tx1 = testTime.now();
        Sending s = prepareSending("O-1", "token");
        authorizeAtGateway(s);

        // 10s: A가 선점
        testTime.set(tx1.plusSeconds(10));
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        long versionAfterClaim = ((Number) taskRow(s.attemptId()).get("version")).longValue();
        assertThat(a.version()).isEqualTo(versionAfterClaim);

        // 11s: 늦은 TX2 Unknown이 선점을 무효화한다
        testTime.set(tx1.plusSeconds(11));
        paymentCompletion.applyResult(s.attemptId(), new GatewayResult.Unknown("timeout"));
        Map<String, Object> afterUnknown = taskRow(s.attemptId());
        assertThat(((Number) afterUnknown.get("version")).longValue()).isGreaterThan(versionAfterClaim);
        assertThat(afterUnknown.get("lease_owner")).isNull();
        assertThat(afterUnknown.get("lease_until")).isNull();
        assertThat(afterUnknown.get("retry_count")).isEqualTo(0);
        assertThat(nextRunAt(s.attemptId())).isEqualTo(tx1.plusSeconds(16).toString());
        assertThat(nextCheckAt(s.attemptId())).isEqualTo(tx1.plusSeconds(16).toString());

        // 16s 직전: 재선점 불가
        testTime.set(tx1.plusSeconds(16).minus(Duration.ofNanos(1_000)));
        assertThat(claimer.claimNext("worker-b")).isEmpty();

        // 16s: 기존 lease 만료 예정(40s)보다 먼저 B가 선점
        testTime.set(tx1.plusSeconds(16));
        ClaimedTask b = claimer.claimNext("worker-b").orElseThrow();

        // 17s: B가 Approved 반영
        testTime.set(tx1.plusSeconds(17));
        recoveryApplier.apply(b, gateway.inquire(b.request()));
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        Map<String, Object> before = taskRow(s.attemptId());

        // 18s: A의 늦은 NotFound는 폐기된다
        testTime.set(tx1.plusSeconds(18));
        recoveryApplier.apply(a, new InquiryResult.NotFound());

        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
    }

    @Test
    void staleClaimIsDiscardedWhileTaskIsStillOpenAfterReclaimByOtherOwner() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        testTime.advance(Duration.ofSeconds(31));
        claimer.claimNext("worker-b").orElseThrow();
        Map<String, Object> before = taskRow(s.attemptId());

        recoveryApplier.apply(a, new InquiryResult.NotFound());

        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(before.get("lease_owner")).isEqualTo("worker-b");
        assertThat(before.get("retry_count")).isEqualTo(0);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
        assertThat(attemptStatus(s.attemptId())).isEqualTo("SENDING");
    }

    @Test
    void staleClaimIsDiscardedWhenSameOwnerReclaims() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask first = claimer.claimNext(OWNER).orElseThrow();
        testTime.advance(Duration.ofSeconds(31));
        ClaimedTask second = claimer.claimNext(OWNER).orElseThrow();
        assertThat(second.version()).isGreaterThan(first.version());
        Map<String, Object> before = taskRow(s.attemptId());

        // owner가 같아도 version이 달라 이전 선점의 결과는 버려진다
        recoveryApplier.apply(first, new InquiryResult.NotFound());

        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
    }

    @Test
    void lateUnknownAloneInvalidatesOpenClaim() {
        Instant tx1 = testTime.now();
        Sending s = prepareSending("O-1", "token");
        testTime.set(tx1.plusSeconds(10));
        ClaimedTask a = claimer.claimNext("worker-a").orElseThrow();
        testTime.set(tx1.plusSeconds(11));
        paymentCompletion.applyResult(s.attemptId(), new GatewayResult.Unknown("timeout"));
        Map<String, Object> before = taskRow(s.attemptId());

        // 재선점 전이라 작업은 PENDING, Attempt는 UNKNOWN이지만 선점은 이미 무효다
        testTime.set(tx1.plusSeconds(12));
        recoveryApplier.apply(a, new InquiryResult.NotFound());

        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(before.get("retry_count")).isEqualTo(0);
        assertThat(nextRunAt(s.attemptId())).isEqualTo(tx1.plusSeconds(16).toString());
    }

    @Test
    void completionBeforeWorkerApplyWins() {
        Sending s = prepareSending("O-1", "token");
        GatewayResult approved = authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();

        paymentCompletion.applyResult(s.attemptId(), approved);
        Map<String, Object> before = taskRow(s.attemptId());
        recoveryApplier.apply(claimed, new InquiryResult.NotFound());

        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        assertThat(before.get("state")).isEqualTo("DONE");
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
    }

    @Test
    void lateCompletionAfterWorkerUnknownIsIgnored() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        worker.runOnce(OWNER);
        assertThat(attemptStatus(s.attemptId())).isEqualTo("UNKNOWN");

        // 늦게 도착한 TX2 승인은 SENDING이 아니므로 무시된다
        paymentCompletion.applyResult(s.attemptId(), new GatewayResult.Approved("LATE-EXT"));
        assertThat(paymentStatus(s.paymentId())).isEqualTo("UNKNOWN");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();

        // 결제사에 승인이 도착했고, 다음 조회가 확정한다
        authorizeAtGateway(s);
        testTime.advance(Duration.ofSeconds(15));
        worker.runOnce(OWNER);

        assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
    }

    @Test
    void concurrentWorkersResolveEachTaskOnce() throws Exception {
        List<Sending> all = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Sending s = prepareSending("O-" + i, "token");
            authorizeAtGateway(s);
            all.add(s);
        }
        testTime.advance(Duration.ofSeconds(10));
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (String owner : List.of("worker-a", "worker-b")) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return worker.runOnce(owner);
                }));
            }
            start.countDown();
            int total = 0;
            for (Future<Integer> f : futures) {
                total += f.get(10, TimeUnit.SECONDS);
            }
            assertThat(total).isEqualTo(10);
        } finally {
            pool.shutdownNow();
        }

        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(10);
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(10);
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE state = 'DONE'")).isEqualTo(10);
        assertThat(count("SELECT COUNT(*) FROM payment WHERE status = 'PAID'")).isEqualTo(10);
    }

    @Test
    void alertIsLoggedOnceEvenWhenApplyKeepsRollingBack(CapturedOutput output) {
        Sending s = prepareSending("O-1", "token");
        GatewayResult.Approved approved = (GatewayResult.Approved) authorizeAtGateway(s);
        // 같은 source_ref를 다른 원장 행이 선점해 반영이 매번 유일 제약에 걸린다
        long legId = jdbcTemplate.queryForObject("SELECT id FROM payment_leg WHERE payment_id = ?", Long.class,
                s.paymentId());
        jdbcTemplate.update("""
                INSERT INTO payment_entry (leg_id, attempt_id, action, amount, source_ref, created_at)
                VALUES (?, NULL, 'AUTHORIZE', 1, ?, NOW(6))""", legId, "A:" + approved.extTxId());
        testTime.advance(Duration.ofMinutes(31));

        worker.runOnce(OWNER);
        Object firstAlertedAt = taskRow(s.attemptId()).get("alerted_at");
        assertThat(firstAlertedAt).isNotNull();
        testTime.advance(Duration.ofSeconds(31));
        worker.runOnce(OWNER);
        testTime.advance(Duration.ofSeconds(31));
        worker.runOnce(OWNER);

        verify(gateway, times(3)).inquire(any());
        verify(applier, times(3)).approve(any(), any(), any(), any(), any());
        assertThat(countOccurrences(output.getAll(), "장기 미확정")).isEqualTo(1);
        // Hibernate가 남기는 제약 위반 로그는 앱 통제 밖이므로, 알림 줄만 검사한다
        String alertLine = output.getAll().lines().filter(l -> l.contains("장기 미확정")).findFirst().orElseThrow();
        assertThat(alertLine).contains("lastOutcome=NONE").doesNotContain(approved.extTxId());
        assertThat(taskRow(s.attemptId()).get("alerted_at")).isEqualTo(firstAlertedAt);
        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(0);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
    }

    @Test
    void claimSkipsTasksNotDueOrLeased() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(9));
        assertThat(claimer.claimNext(OWNER)).as("아직 실행 시각 전").isEmpty();

        testTime.advance(Duration.ofSeconds(1));
        assertThat(claimer.claimNext(OWNER)).as("기한 도래").isPresent();
        assertThat(claimer.claimNext("worker-b")).as("lease 유효").isEmpty();
        assertThat(taskRow(s.attemptId()).get("lease_owner")).isEqualTo(OWNER);
    }

    @Test
    void failureOfOneTaskDoesNotStopTheRun() {
        Sending first = prepareSending("O-1", "token");
        Sending second = prepareSending("O-2", "token");
        authorizeAtGateway(first);
        authorizeAtGateway(second);
        testTime.advance(Duration.ofSeconds(10));
        org.mockito.Mockito.doThrow(new IllegalStateException("boom-sentinel")).doCallRealMethod()
                .when(gateway).inquire(any());

        int processed = worker.runOnce(OWNER);

        assertThat(processed).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE state = 'DONE'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE lease_owner IS NOT NULL")).isEqualTo(1);
    }
}
