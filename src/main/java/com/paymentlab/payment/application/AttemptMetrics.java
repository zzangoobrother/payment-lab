package com.paymentlab.payment.application;

import com.paymentlab.payment.application.AttemptMeters.Operation;
import com.paymentlab.payment.application.AttemptMeters.Phase;
import com.paymentlab.payment.application.AttemptMeters.Result;
import com.paymentlab.payment.domain.NotSentReason;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.shared.Channel;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 시도 지표의 기록 창구. 결과는 반영 트랜잭션이 커밋된 뒤에만 세고, 지표의 예외는 여기서 잡는다.
 * {@code afterCommit}의 예외는 커밋된 뒤에 호출자에게 전파되므로, 잡지 않으면 성공한 반영이 실패로 다뤄진다.
 * 태그 값은 호출 시점에 꺼내 두며 콜백에서는 엔티티를 읽지 않는다.
 */
@Component
public class AttemptMetrics {

    private static final Logger log = LoggerFactory.getLogger(AttemptMetrics.class);

    private final AttemptMeters meters;

    public AttemptMetrics(AttemptMeters meters) {
        this.meters = meters;
    }

    /** 첫 응답을 반영했다. 활성 트랜잭션이 커밋된 뒤에 센다. */
    public void initial(Payment payment, PaymentAttempt attempt, Operation operation, Result result) {
        countInitial(payment, attempt, operation, result, null);
    }

    public void initialNotSent(Payment payment, PaymentAttempt attempt, Operation operation, NotSentReason reason) {
        countInitial(payment, attempt, operation, Result.NOT_SENT, reason);
    }

    /** 복구 조회로 확정했다. 결과와 소요 시간을 함께 커밋 뒤에 남긴다. */
    public void recovered(Payment payment, PaymentAttempt attempt, Operation operation, Result result, Instant now) {
        safely(() -> {
            String provider = attempt.provider();
            Channel channel = payment.channel();
            Duration elapsed = Duration.between(attempt.createdAt(), now);
            NotSentReason reason = result == Result.NOT_SENT ? NotSentReason.CONFIRMED_NOT_PROCESSED : null;
            afterCommit(() -> {
                // 하나가 실패해도 다른 하나는 남긴다
                safely(() -> meters.countResult(provider, channel, operation, Phase.RECOVERY, result, reason));
                safely(() -> meters.recordRecovery(provider, operation, elapsed));
            });
        });
    }

    /** 트랜잭션 밖의 결제사 호출. 바로 남긴다. */
    public void called(String provider, Channel channel, Operation operation, Duration elapsed) {
        safely(() -> meters.recordCall(provider, channel, operation, elapsed));
    }

    private void countInitial(Payment payment, PaymentAttempt attempt, Operation operation, Result result,
            NotSentReason reason) {
        safely(() -> {
            String provider = attempt.provider();
            Channel channel = payment.channel();
            afterCommit(() -> safely(
                    () -> meters.countResult(provider, channel, operation, Phase.INITIAL, result, reason)));
        });
    }

    private static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    /** 지표의 실패는 결제 흐름으로 내보내지 않는다. 예외 메시지는 남기지 않는다. */
    private static void safely(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("시도 지표 기록 실패: exception={}", e.getClass().getName());
        }
    }
}
