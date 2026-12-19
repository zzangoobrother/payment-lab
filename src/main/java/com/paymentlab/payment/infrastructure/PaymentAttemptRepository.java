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

    /** 승인 원장(AUTHORIZE)에 기록된 Attempt의 결제사 거래 ID. 취소 요청의 원거래 ID로 쓴다. */
    @Query("""
            select a.extTxId from PaymentAttempt a join PaymentEntry e on e.attemptId = a.id
            where e.legId = :legId and e.action = 'AUTHORIZE'""")
    Optional<String> findAuthorizationExtTxIdByLegId(@Param("legId") long legId);

    /** 승인 원장의 Attempt가 쓴 결제사. 취소는 승인한 결제사로 보낸다. */
    @Query("""
            select a.provider from PaymentAttempt a join PaymentEntry e on e.attemptId = a.id
            where e.legId = :legId and e.action = 'AUTHORIZE'""")
    Optional<String> findAuthorizationProviderByLegId(@Param("legId") long legId);

    /** Leg의 해당 operation 시도 중 가장 큰 번호. 시도가 없으면 0. */
    @Query("select coalesce(max(a.attemptNo), 0) from PaymentAttempt a where a.legId = :legId and a.operation = :operation")
    int maxAttemptNo(@Param("legId") long legId, @Param("operation") String operation);
}
