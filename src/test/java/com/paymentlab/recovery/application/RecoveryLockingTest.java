package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 실제 MySQL 잠금 순서(Payment -> Leg -> Attempt -> 작업)를 검증한다. 모든 대기는 10초로 제한한다. */
class RecoveryLockingTest extends RecoveryScenarios {

    @Autowired
    PaymentCompletion paymentCompletion;
    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void claimDoesNotDeadlockWithCompletionHoldingAttempt() throws Exception {
        Sending s = prepareSending("O-1", "token");
        GatewayResult approved = authorizeAtGateway(s);
        CountDownLatch reachedApprove = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        // TX2는 이 시점에 Payment/Leg/Attempt 잠금에 이어 작업 행까지 잠갔다(DONE 판정을 도메인 변경 전에 하기 위해서다)
        // approve는 MANDATORY 프록시라 스텁 등록 호출도 트랜잭션 안에서 해야 한다
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                doAnswer(invocation -> {
                    reachedApprove.countDown();
                    if (!resume.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("재개 신호 대기 시간 초과");
                    }
                    return invocation.callRealMethod();
                }).when(applier).approve(any(), any(), any(), any(), any()));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> completion = pool.submit(() -> paymentCompletion.applyResult(s.attemptId(), approved));
            assertThat(reachedApprove.await(10, TimeUnit.SECONDS)).isTrue();
            // 시계는 제어 스레드에서만, TX2가 멈춘 것을 확인한 뒤에 옮긴다
            testTime.advance(Duration.ofSeconds(10));

            // 선점은 SKIP LOCKED라 TX2가 쥔 작업 행을 건너뛰고, 잠금 없이 읽는 Attempt 때문에 막히지도 않는다
            Future<Optional<ClaimedTask>> claim = pool.submit(() -> claimer.claimNext("worker-a"));
            assertThat(claim.get(10, TimeUnit.SECONDS)).isEmpty();

            resume.countDown();
            completion.get(10, TimeUnit.SECONDS);

            assertThat(paymentStatus(s.paymentId())).isEqualTo("PAID");
            assertThat(taskRow(s.attemptId()).get("state")).isEqualTo("DONE");
            assertThat(count("SELECT COUNT(*) FROM payment_entry")).isEqualTo(1);
            assertThat(claimer.claimNext("worker-a")).isEmpty();
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }
}
