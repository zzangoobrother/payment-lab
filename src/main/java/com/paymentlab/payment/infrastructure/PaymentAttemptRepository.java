package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentAttempt;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentAttemptRepository extends JpaRepository<PaymentAttempt, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from PaymentAttempt e where e.id = :id")
    Optional<PaymentAttempt> findForUpdateById(@Param("id") long id);

    /** 엔티티를 영속성 컨텍스트에 올리지 않고 소속 Leg ID만 읽는다. */
    @Query("select e.legId from PaymentAttempt e where e.id = :id")
    Optional<Long> findLegIdById(@Param("id") long id);

    /**
     * 승인 원장(AUTHORIZE)에 기록된 Attempt의 결제사와 거래 ID를 한 번에 읽는다. 승인은 확정 뒤 바뀌지 않는다.
     * 원장이 다른 Leg의 Attempt를 가리키면 다른 결제의 거래를 취소할 수 있으므로, 같은 Leg의 성공한 승인 Attempt만 인정한다.
     */
    @Query("""
            select new com.paymentlab.payment.infrastructure.AuthorizationReference(a.provider, a.extTxId)
            from PaymentAttempt a join PaymentEntry e on e.attemptId = a.id
            where e.legId = :legId and e.action = 'AUTHORIZE'
                and a.legId = :legId and a.operation = 'AUTHORIZE'
                and a.status = com.paymentlab.payment.domain.AttemptStatus.SUCCEEDED""")
    Optional<AuthorizationReference> findAuthorizationReferenceByLegId(@Param("legId") long legId);

    /** Leg의 해당 operation 시도 중 가장 큰 번호. 시도가 없으면 0. */
    @Query("select coalesce(max(a.attemptNo), 0) from PaymentAttempt a where a.legId = :legId and a.operation = :operation")
    int maxAttemptNo(@Param("legId") long legId, @Param("operation") String operation);

    /** Leg의 해당 operation 시도 수. 보상 취소 상한은 이 값으로 센다. */
    long countByLegIdAndOperation(long legId, String operation);
}
