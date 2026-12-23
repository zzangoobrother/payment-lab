package com.paymentlab.ops.infrastructure;

import com.paymentlab.payment.domain.AttemptStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Repository;

/** 운영 API가 Attempt에서 읽는 값: 목록·재시도 응답의 paymentId와 재시도 허용 판정용 상태. 어느 조회도 잠그지 않는다. */
@Repository
public class AttemptPaymentLookup {

    @PersistenceContext
    private EntityManager em;

    /** 엔티티를 싣지 않고 상태 값만 읽는다. 락 순서상 작업 행을 잠근 뒤에 Attempt를 잠글 수 없기 때문이다. */
    public Optional<AttemptStatus> attemptStatus(long attemptId) {
        return em.createQuery("select a.status from PaymentAttempt a where a.id = :id", AttemptStatus.class)
                .setParameter("id", attemptId)
                .getResultStream()
                .findFirst();
    }

    /** attemptId -> paymentId. */
    public Map<Long, Long> paymentIdsByAttemptId(Collection<Long> attemptIds) {
        Map<Long, Long> result = new HashMap<>();
        if (attemptIds.isEmpty()) {
            return result;
        }
        List<Object[]> rows = em.createQuery(
                "select a.id, l.paymentId from PaymentAttempt a join PaymentLeg l on l.id = a.legId"
                        + " where a.id in :ids", Object[].class)
                .setParameter("ids", attemptIds)
                .getResultList();
        for (Object[] row : rows) {
            result.put((Long) row[0], (Long) row[1]);
        }
        return result;
    }
}
