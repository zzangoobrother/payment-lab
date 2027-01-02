package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentCancelItem;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentCancelItemRepository extends JpaRepository<PaymentCancelItem, Long> {

    List<PaymentCancelItem> findByCancelId(long cancelId);

    List<PaymentCancelItem> findByCancelIdIn(Collection<Long> cancelIds);

    /** 결제에서 취소가 완료된 확정본 품목의 ID. */
    @Query("""
            select i.completedLineId from PaymentCancelItem i, PaymentCancel c
            where i.cancelId = c.id and c.paymentId = :paymentId and i.completedLineId is not null""")
    Set<Long> findCompletedLineIds(@Param("paymentId") long paymentId);

    /** 취소 건이 대상으로 하는 품목 번호를 확정본 줄의 ID 순으로 읽는다. */
    @Query("""
            select l.itemRef from PaymentCancelItem i, PaymentQuoteLine l
            where i.quoteLineId = l.id and i.cancelId = :cancelId
            order by l.id""")
    List<String> findItemRefs(@Param("cancelId") long cancelId);
}
