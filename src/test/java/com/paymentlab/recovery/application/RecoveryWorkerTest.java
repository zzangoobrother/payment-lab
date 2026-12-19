package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(OutputCaptureExtension.class)
class RecoveryWorkerTest extends RecoveryScenarios {

    private static final String OWNER = "worker-a";
    private static final String FMT = "'%Y-%m-%dT%H:%i:%sZ'";

    @Autowired
    RecoveryWorker worker;
    @Autowired
    RecoveryApplier recoveryApplier;
    @Autowired
    PaymentCompletion paymentCompletion;
    @Autowired
    PaymentService paymentService;
    @Autowired
    PlatformTransactionManager transactionManager;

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
        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(1);
        assertThat(nextRunAt(s.attemptId())).isEqualTo(testTime.now().plusSeconds(15).toString());
        assertThat(nextCheckAt(s.attemptId())).isEqualTo(nextRunAt(s.attemptId()));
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

        recoveryApplier.apply(claimed, gateway.inquire(claimed.authorizationInquiry()));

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
        recoveryApplier.apply(b, gateway.inquire(b.authorizationInquiry()));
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
        recoveryApplier.apply(b, gateway.inquire(b.authorizationInquiry()));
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
        for (int i = 0; i < 10; i++) {
            authorizeAtGateway(prepareSending("O-" + i, "token"));
        }
        testTime.advance(Duration.ofSeconds(10));
        ConcurrentLinkedQueue<String> requestIds = new ConcurrentLinkedQueue<>();
        AtomicBoolean firstTaken = new AtomicBoolean();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch otherEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        // 첫 조회만 멈춰 두 작업자의 조회 구간을 실제로 겹친다. 실제 결제사 조회는 그대로 수행한다
        doAnswer(invocation -> {
            requestIds.add(((InquiryRequest) invocation.getArgument(0)).merchantRequestId());
            if (firstTaken.compareAndSet(false, true)) {
                firstEntered.countDown();
                assertThat(releaseFirst.await(10, TimeUnit.SECONDS)).isTrue();
            } else {
                otherEntered.countDown();
            }
            return invocation.callRealMethod();
        }).when(gateway).inquire(any());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> a = pool.submit(() -> worker.runOnce("worker-a"));
            assertThat(firstEntered.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Integer> b = pool.submit(() -> worker.runOnce("worker-b"));
            // A가 멈춘 채로 B가 다른 요청의 조회에 들어갔음을 확인한 뒤 A를 푼다
            assertThat(otherEntered.await(10, TimeUnit.SECONDS)).isTrue();
            // B는 진입 신호 뒤에도 다음 작업으로 계속 진행하므로 크기는 2 이상일 수 있다
            assertThat(requestIds).hasSizeGreaterThanOrEqualTo(2).doesNotHaveDuplicates();
            releaseFirst.countDown();

            int countA = a.get(10, TimeUnit.SECONDS);
            int countB = b.get(10, TimeUnit.SECONDS);
            assertThat(countA).isGreaterThanOrEqualTo(1);
            assertThat(countB).isGreaterThanOrEqualTo(1);
            assertThat(countA + countB).isEqualTo(10);
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
        }

        assertThat(requestIds).hasSize(10).doesNotHaveDuplicates();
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
        // 2b: 반영 실패는 lease 만료가 아니라 재예약 백오프(5초 -> 15초)에 따라 다시 선점된다
        testTime.set(Instant.parse(nextRunAt(s.attemptId())));
        worker.runOnce(OWNER);
        testTime.set(Instant.parse(nextRunAt(s.attemptId())));
        worker.runOnce(OWNER);

        // 3회째 실패에서 격리되어 더 선점되지 않는다
        assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("PARKED");
        assertThat(taskRow(s.attemptId()).get("apply_failure_count")).isEqualTo(3);
        testTime.advance(Duration.ofMinutes(10));
        assertThat(worker.runOnce(OWNER)).isZero();
        verify(gateway, times(3)).inquire(any());
        verify(applier, times(3)).approve(any(), any(), any(), any(), any());
        assertThat(countOccurrences(output.getAll(), "장기 미확정")).isEqualTo(1);
        String alertLine = output.getAll().lines().filter(l -> l.contains("장기 미확정")).findFirst().orElseThrow();
        assertThat(alertLine).contains("lastOutcome=NONE");
        // 알림 문구에 작업 유형(승인)이 드러난다
        assertThat(alertLine).contains("승인 결과가 장기 미확정입니다");
        // Hibernate 제약 위반 로그를 포함한 전체 출력에 외부 거래 ID가 남지 않아야 한다
        assertThat(output.getAll()).doesNotContain(approved.extTxId());
        assertThat(taskRow(s.attemptId()).get("alerted_at")).isEqualTo(firstAlertedAt);
        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(0);
        assertThat(paymentStatus(s.paymentId())).isEqualTo("PROCESSING");
    }

    @Test
    void expiredFailedTaskDoesNotStarveOtherDueTasks() {
        Sending a = prepareSending("O-A", "token");
        Sending b = prepareSending("O-B", "token");
        authorizeAtGateway(a);
        authorizeAtGateway(b);
        testTime.advance(Duration.ofSeconds(10));
        AtomicBoolean failA = new AtomicBoolean(true);
        // A의 반영만 실패시키고, 실패하기 직전에 시계를 lease(30s)보다 길게 옮겨 다음 선점 때 lease가 만료돼 있게 한다
        // approve는 MANDATORY 프록시라 스텁 등록 호출도 트랜잭션 안에서 해야 한다
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doAnswer(invocation -> {
            long attemptId = ((PaymentAttempt) invocation.getArgument(2)).id();
            if (failA.get() && attemptId == a.attemptId()) {
                testTime.advance(Duration.ofSeconds(31));
                throw new IllegalStateException("apply-boom");
            }
            return invocation.callRealMethod();
        }).when(applier).approve(any(), any(), any(), any(), any()));

        int claimed = worker.runOnce(OWNER);

        ArgumentCaptor<InquiryRequest> inquiries = ArgumentCaptor.forClass(InquiryRequest.class);
        verify(gateway, atLeastOnce()).inquire(inquiries.capture());
        String aRequestId = a.prepared().request().merchantRequestId();
        long aInquiries = inquiries.getAllValues().stream()
                .filter(r -> r.merchantRequestId().equals(aRequestId)).count();
        assertThat(aInquiries).as("한 번의 실행에서 A는 한 번만 선점된다").isEqualTo(1);
        assertThat(claimed).isEqualTo(2);
        assertThat(paymentStatus(b.paymentId())).isEqualTo("PAID");
        assertThat(taskRow(b.attemptId()).get("state")).isEqualTo("DONE");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
        assertThat(paymentStatus(a.paymentId())).isEqualTo("PROCESSING");
        assertThat(count("SELECT COUNT(*) FROM payment_entry e JOIN payment_leg l ON e.leg_id = l.id"
                + " WHERE l.payment_id = ?", a.paymentId())).isZero();
        // 2b: 실패한 A는 lease 만료를 기다리지 않고 실패 기록과 함께 5초 백오프로 재예약된다
        Map<String, Object> failedA = taskRow(a.attemptId());
        assertThat(failedA.get("state")).isEqualTo("PENDING");
        assertThat(failedA.get("apply_failure_count")).isEqualTo(1);
        assertThat(failedA.get("lease_owner")).isNull();
        assertThat(nextRunAt(a.attemptId())).isEqualTo(testTime.now().plusSeconds(5).toString());

        // 장애가 풀리고 A의 재예약 시각(5초 뒤)이 지나면 다음 실행에서 A도 복구된다
        failA.set(false);
        testTime.advance(Duration.ofSeconds(31));
        worker.runOnce(OWNER);

        assertThat(paymentStatus(a.paymentId())).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(2);
    }

    @Test
    void claimNextWithExclusionSkipsExcludedTask() {
        Sending a = prepareSending("O-A", "token");
        Sending b = prepareSending("O-B", "token");
        testTime.advance(Duration.ofSeconds(10));

        ClaimedTask first = claimer.claimNext(OWNER, Set.of()).orElseThrow();
        assertThat(first.attemptId()).as("빈 제외 목록은 기존과 같다").isEqualTo(a.attemptId());
        ClaimedTask second = claimer.claimNext(OWNER, Set.of(first.taskId())).orElseThrow();
        assertThat(second.attemptId()).isEqualTo(b.attemptId());
        assertThat(claimer.claimNext(OWNER, Set.of(first.taskId(), second.taskId()))).isEmpty();
    }

    @Test
    void exclusionDoesNotBypassPerRunLimit() {
        for (int i = 0; i < 12; i++) {
            prepareSending("O-" + i, "token");
        }
        testTime.advance(Duration.ofSeconds(10));
        stubInquiry(new InquiryResult.Pending());

        // 기본 max-tasks-per-run은 10이다. 제외 목록이 커져도 한도를 넘겨 선점하지 않는다
        assertThat(worker.runOnce(OWNER)).isEqualTo(10);
        verify(gateway, times(10)).inquire(any());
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
    void failureOfOneTaskDoesNotStopTheRun(CapturedOutput output) {
        Sending first = prepareSending("O-1", "token");
        Sending second = prepareSending("O-2", "token");
        authorizeAtGateway(first);
        authorizeAtGateway(second);
        testTime.advance(Duration.ofSeconds(10));
        doThrow(new IllegalStateException("boom-sentinel")).doCallRealMethod()
                .when(gateway).inquire(any());

        int processed = worker.runOnce(OWNER);

        assertThat(processed).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE state = 'DONE'")).isEqualTo(1);
        // 2b: 조회 예외는 INQUIRY_EXCEPTION 반영 실패로 기록·재예약되므로 lease가 남지 않는다(2a는 선점된 채 남았다)
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE lease_owner IS NOT NULL")).isZero();
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE state = 'PENDING' AND apply_failure_count = 1"
                + " AND last_failure = 'INQUIRY_EXCEPTION'")).isEqualTo(1);
        assertThat(output.getAll()).contains("IllegalStateException").doesNotContain("boom-sentinel");
    }

    @Test
    void claimFailureEndsRunWithoutInquiry() {
        prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        doThrow(new IllegalStateException("claim-boom")).when(claimer).claimNext(any(), any());

        int processed = worker.runOnce(OWNER);

        assertThat(processed).isZero();
        verify(gateway, never()).inquire(any());
    }

    @Test
    void runOnceInsideCallerTransactionIsRejectedWithoutSideEffects() {
        Sending s = prepareSending("O-1", "token");
        testTime.advance(Duration.ofSeconds(10));
        Map<String, Object> before = taskRow(s.attemptId());

        assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> worker.runOnce(OWNER)))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(taskRow(s.attemptId())).isEqualTo(before);
        verify(gateway, never()).inquire(any());
        assertThat(mockGateway.stats().inquireCalls()).isZero();
    }

    @Test
    void gatewayInquireRunsOutsideAnyTransaction() {
        prepareSending("O-1", "token");
        prepareSending("O-2", "token");
        testTime.advance(Duration.ofSeconds(10));
        List<Boolean> transactionActive = new java.util.concurrent.CopyOnWriteArrayList<>();
        doAnswer(invocation -> {
            transactionActive.add(TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.callRealMethod();
        }).when(gateway).inquire(any());

        assertThat(worker.runOnce(OWNER)).isEqualTo(2);

        assertThat(transactionActive).hasSize(2).containsOnly(false);
    }

    private ClaimedTask forge(ClaimedTask claimOfA, Sending other, String merchantRequestId) {
        var req = other.prepared().request();
        return new ClaimedTask(claimOfA.taskId(), other.attemptId(), claimOfA.taskType(), claimOfA.operation(),
                claimOfA.version(), claimOfA.owner(), req.provider(),
                merchantRequestId != null ? merchantRequestId : req.merchantRequestId(), req.requestedAt(), null,
                Optional.empty());
    }

    private List<Object> snapshot(Sending a, Sending b) {
        return List.of(taskRow(a.attemptId()), taskRow(b.attemptId()),
                paymentStatus(a.paymentId()), paymentStatus(b.paymentId()),
                legStatus(a.paymentId()), legStatus(b.paymentId()),
                attemptStatus(a.attemptId()), attemptStatus(b.attemptId()),
                count("SELECT COUNT(*) FROM payment_entry"));
    }

    @Test
    void claimOfOneTaskCannotResolveAnotherAttempt() {
        Sending a = prepareSending("O-A", "token");
        Sending b = prepareSending("O-B", "token");
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask claimA = claimer.claimNext(OWNER).orElseThrow();
        assertThat(claimA.attemptId()).isEqualTo(a.attemptId());
        List<Object> before = snapshot(a, b);

        recoveryApplier.apply(forge(claimA, b, null), new InquiryResult.Approved("EXT-B", Money.won(AMOUNT)));

        assertThat(snapshot(a, b)).isEqualTo(before);
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
    }

    @Test
    void requestNotMatchingLockedAttemptIsDiscarded() {
        Sending a = prepareSending("O-A", "token");
        Sending b = prepareSending("O-B", "token");
        testTime.advance(Duration.ofSeconds(10));
        ClaimedTask claimA = claimer.claimNext(OWNER).orElseThrow();
        List<Object> before = snapshot(a, b);

        // taskId와 attemptId는 정상이고 조회 요청의 merchantRequestId만 다르다
        recoveryApplier.apply(forge(claimA, a, "other-request-id"),
                new InquiryResult.Approved("EXT-A", Money.won(AMOUNT)));

        assertThat(snapshot(a, b)).isEqualTo(before);
    }

    @Test
    void amountMismatchWarnsOncePerReentry(CapturedOutput output) {
        Sending s = prepareSending("O-1", "token");
        InquiryResult mismatch = new InquiryResult.Approved("EXT-SENTINEL-77", Money.won(79_123));
        InquiryResult failed = new InquiryResult.Failed("timeout");

        testTime.advance(Duration.ofSeconds(10));
        stubInquiry(mismatch);
        worker.runOnce(OWNER);
        testTime.set(Instant.parse(nextRunAt(s.attemptId())));
        stubInquiry(failed);
        worker.runOnce(OWNER);
        testTime.set(Instant.parse(nextRunAt(s.attemptId())));
        stubInquiry(mismatch);
        worker.runOnce(OWNER);
        assertThat(countOccurrences(output.getAll(), "조회 금액 불일치")).isEqualTo(2);

        // 연속 불일치는 WARN을 더하지 않는다
        testTime.set(Instant.parse(nextRunAt(s.attemptId())));
        worker.runOnce(OWNER);

        assertThat(countOccurrences(output.getAll(), "조회 금액 불일치")).isEqualTo(2);
        assertThat(taskRow(s.attemptId()).get("last_outcome")).isEqualTo("AMOUNT_MISMATCH");
        assertThat(taskRow(s.attemptId()).get("retry_count")).isEqualTo(4);
        assertThat(output.getAll()).doesNotContain("79123", "EXT-SENTINEL-77");
    }
}
