package com.paymentlab.ops.infrastructure;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Repository;

/** Attempt가 속한 결제 ID를 한 번에 찾는다. 목록 응답에 paymentId를 채우는 데만 쓴다. */
@Repository
public class AttemptPaymentLookup {

    @PersistenceContext
    private EntityManager em;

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
