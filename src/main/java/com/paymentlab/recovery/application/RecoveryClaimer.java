package com.paymentlab.recovery.application;

import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.infrastructure.AuthorizationReference;
import com.paymentlab.payment.infrastructure.PaymentAttemptRepository;
import com.paymentlab.payment.infrastructure.PaymentLegRepository;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository.Candidate;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.LongFunction;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 선점(짧은 TX). 작업 행만 잠그고 Attempt·Leg는 잠금 없이 읽는다. 결과 반영(TX2·작업자)은
 * Payment -> Leg -> Attempt -> 작업 순서로 잠그므로, 여기서 반대 순서로 잠금을 잡지 않아야 교착이 없다.
 */
@Component
public class RecoveryClaimer {

    /** 결제사별 선점이 후보를 한 번에 읽는 수. */
    private static final Limit PAGE = Limit.of(50);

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

    /**
     * 운영 루프는 쓰지 않는다. 테스트가 결제사를 가리지 않고 돌릴 때 쓴다.
     * 제외 목록 없이 선점한다(한 번의 실행 안에서 반복 호출하는 경우는 {@link #claimNext(String, Set)}를 쓴다).
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ClaimedTask> claimNext(String owner) {
        return claimNext(owner, Set.of());
    }

    /**
     * 운영 루프는 쓰지 않는다. 테스트가 결제사를 가리지 않고 돌릴 때 쓴다.
     * 후보 선택 단계에서 {@code excludedTaskIds}의 작업을 뺀다. 작업자가 한 번의 실행에서 이미 선점한 작업 ID를 넘긴다.
     * 반영 실패는 기록기(RecoveryFailureRecorder)가 백오프로 재예약하고 lease를 비우므로 보통 같은 실행에서 다시 후보가 되지 않는다.
     * 기록기까지 실패하면 작업이 lease를 쥔 채 남아 lease가 만료된 뒤 다시 첫 후보가 되는데(2a 동작), 제외 목록은
     * 그 작업이 같은 실행의 뒤 작업을 막지 않게 하는 안전장치다.
     * 보장: 한 실행 안에서 한 작업은 최대 한 번만 선점된다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ClaimedTask> claimNext(String owner, Set<Long> excludedTaskIds) {
        // claimNextDue와 claim에 같은 now를 넘겨야 두 곳의 시각 조건이 어긋나지 않는다
        Instant now = clock.instant();
        // 네이티브 쿼리는 빈 IN 목록을 받을 수 없어 비어 있으면 기존 쿼리를 그대로 쓴다
        Optional<RecoveryTask> found = excludedTaskIds.isEmpty()
                ? tasks.claimNextDue(now)
                : tasks.claimNextDueExcluding(now, excludedTaskIds);
        return found.map(task -> take(task, owner, now, false));
    }

    /** 그 결제사의 실행 시각이 된 작업만 선점한다. 작업 행 하나만 잠근다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ClaimedTask> claimNext(String owner, String provider, Set<Long> excludedTaskIds) {
        Instant now = clock.instant();
        return lockFirst((afterAt, afterId) -> tasks.findDueCandidates(provider, now, afterAt, afterId, PAGE),
                id -> excludedTaskIds.contains(id) ? Optional.empty() : tasks.lockDue(id, now))
                .map(task -> take(task, owner, now, false));
    }

    /** 의심스러운 결제사의 정찰 대상(설계 5.3) 가운데 마지막 확인이 가장 오래된 한 건을 선점한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ClaimedTask> claimProbe(String owner, String provider) {
        Instant now = clock.instant();
        return lockFirst(
                (afterAt, afterId) -> tasks.findProbeCandidates(provider, now, afterAt, afterId, PAGE),
                id -> tasks.lockProbe(id, now))
                .map(task -> take(task, owner, now, true));
    }

    /**
     * 후보를 순서대로 하나씩 잠가 처음 성공한 것을 돌려준다. 한 쪽을 모두 놓치면 그 뒤의 다음 쪽을 읽고,
     * 후보가 더 없을 때만 빈 값이다. 앞의 후보가 모두 잠겨 있어도 뒤의 작업이 가려지지 않는다.
     */
    private static Optional<RecoveryTask> lockFirst(BiFunction<Instant, Long, List<Candidate>> page,
            LongFunction<Optional<RecoveryTask>> lock) {
        Instant afterAt = Instant.EPOCH;
        long afterId = 0;
        while (true) {
            List<Candidate> candidates = page.apply(afterAt, afterId);
            for (Candidate candidate : candidates) {
                Optional<RecoveryTask> locked = lock.apply(candidate.id());
                if (locked.isPresent()) {
                    return locked;
                }
            }
            if (candidates.size() < PAGE.max()) {
                return Optional.empty();
            }
            Candidate last = candidates.getLast();
            afterAt = last.sortedAt();
            afterId = last.id();
        }
    }

    private ClaimedTask take(RecoveryTask task, String owner, Instant now, boolean probe) {
        // 잠금 없는 조회: 조회 요청 구성과 알림 판단에만 쓴다
        PaymentAttempt attempt = attempts.findById(task.attemptId())
                .orElseThrow(() -> new NoSuchElementException("Attempt를 찾을 수 없습니다: " + task.attemptId()));
        long paymentId = legs.findPaymentIdById(attempt.legId())
                .orElseThrow(() -> new NoSuchElementException("Leg를 찾을 수 없습니다: " + attempt.legId()));

        Instant leaseUntil = now.plus(properties.taskLease());
        if (probe) {
            task.claimForProbe(owner, leaseUntil, now);
        } else {
            task.claim(owner, leaseUntil, now);
        }

        // 반영 트랜잭션의 롤백과 무관하게, 선점 트랜잭션에서 최초 한 번만 기록한다
        Optional<RecoveryAlert> alert = Optional.empty();
        if (!attempt.createdAt().plus(properties.alertAfter()).isAfter(now) && task.markAlerted(now)) {
            alert = Optional.of(new RecoveryAlert(task.taskType(), paymentId, attempt.id(), task.retryCount(),
                    Duration.between(attempt.createdAt(), now), task.lastOutcome()));
        }

        // @Version은 flush 때 증가한다. flush 전에 읽으면 커밋된 값보다 1 작아 자기 반영까지 거부된다
        entityManager.flush();
        long version = task.version();

        // 취소 작업만 원거래 외부 거래 ID가 필요하다. 승인 원장이 확정된 뒤에만 취소가 시작되므로 잠금 없이 읽는다
        String originalExtTxId = "CANCEL".equals(attempt.operation())
                ? attempts.findAuthorizationReferenceByLegId(attempt.legId()).map(AuthorizationReference::extTxId)
                        .orElse(null)
                : null;
        return new ClaimedTask(task.id(), attempt.id(), task.taskType(), attempt.operation(), version, owner,
                attempt.provider(), attempt.merchantRequestId(), attempt.createdAt(), originalExtTxId, alert, probe);
    }
}
