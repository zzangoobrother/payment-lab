package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 선점(짧은 TX). 작업 행만 잠그고 Attempt·Leg는 잠금 없이 읽는다. 결과 반영(TX2·작업자)은
 * Payment -> Leg -> Attempt -> 작업 순서로 잠그므로, 여기서 반대 순서로 잠금을 잡지 않아야 교착이 없다.
 */
@Component
public class RecoveryClaimer {

    private final RecoveryTaskRepository tasks;
    private final PaymentAttemptRepository attempts;
    private final PaymentLegRepository legs;
    private final EntityManager entityManager;
    private final RecoveryProperties properties;
    private final Clock clock;

    public RecoveryClaimer(RecoveryTaskRepository tasks, PaymentAttemptRepository attempts,
            PaymentLegRepository legs, EntityManager entityManager, RecoveryProperties properties, Clock clock) {
        this.tasks = tasks;
        this.attempts = attempts;
        this.legs = legs;
        this.entityManager = entityManager;
        this.properties = properties;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ClaimedTask> claimNext(String owner) {
        // claimNextDue와 claim에 같은 now를 넘겨야 두 곳의 시각 조건이 어긋나지 않는다
        Instant now = clock.instant();
        Optional<RecoveryTask> found = tasks.claimNextDue(now);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        RecoveryTask task = found.get();

        // 잠금 없는 조회: 조회 요청 구성과 알림 판단에만 쓴다
        PaymentAttempt attempt = attempts.findById(task.attemptId())
                .orElseThrow(() -> new NoSuchElementException("Attempt를 찾을 수 없습니다: " + task.attemptId()));
        long paymentId = legs.findPaymentIdById(attempt.legId())
                .orElseThrow(() -> new NoSuchElementException("Leg를 찾을 수 없습니다: " + attempt.legId()));

        task.claim(owner, now.plus(properties.taskLease()), now);

        // 반영 트랜잭션의 롤백과 무관하게, 선점 트랜잭션에서 최초 한 번만 기록한다
        Optional<RecoveryAlert> alert = Optional.empty();
        if (!attempt.createdAt().plus(properties.alertAfter()).isAfter(now) && task.markAlerted(now)) {
            alert = Optional.of(new RecoveryAlert(paymentId, attempt.id(), task.retryCount(),
                    Duration.between(attempt.createdAt(), now), task.lastOutcome()));
        }

        // @Version은 flush 때 증가한다. flush 전에 읽으면 커밋된 값보다 1 작아 자기 반영까지 거부된다
        entityManager.flush();
        long version = task.version();

        InquiryRequest request = new InquiryRequest(attempt.provider(), attempt.merchantRequestId(),
                attempt.createdAt());
        return Optional.of(new ClaimedTask(task.id(), attempt.id(), version, owner, request, alert));
    }
}
