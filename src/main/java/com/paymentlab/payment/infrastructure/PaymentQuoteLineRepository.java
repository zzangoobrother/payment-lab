package com.paymentlab.payment.infrastructure;

import com.paymentlab.payment.domain.PaymentQuoteLine;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentQuoteLineRepository extends JpaRepository<PaymentQuoteLine, Long> {

    /** 결제의 확정본 줄을 itemRef 순(컬럼 collation의 바이트 순)으로 읽는다. 확정본이 없으면 빈 목록이다. */
    @Query("""
            select l from PaymentQuoteLine l, PaymentQuote q
            where l.quoteId = q.id and q.paymentId = :paymentId
            order by l.itemRef""")
    List<PaymentQuoteLine> findByPaymentId(@Param("paymentId") long paymentId);
}
