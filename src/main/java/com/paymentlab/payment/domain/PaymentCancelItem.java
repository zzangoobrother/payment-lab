package com.paymentlab.payment.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 취소 건이 대상으로 하는 확정본 품목 하나. 취소가 확정되면 완료 표시를 남긴다. */
@Entity
@Table(name = "payment_cancel_item")
public class PaymentCancelItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "cancel_id", nullable = false)
    private long cancelId;

    @Column(name = "quote_line_id", nullable = false)
    private long quoteLineId;

    /** 완료하면 quoteLineId로 채운다. 유일 제약이 같은 품목의 완료 표시가 둘이 되는 것을 막는다. */
    @Column(name = "completed_line_id")
    private Long completedLineId;

    protected PaymentCancelItem() {
    }

    private PaymentCancelItem(long cancelId, long quoteLineId) {
        this.cancelId = cancelId;
        this.quoteLineId = quoteLineId;
    }

    public static PaymentCancelItem of(long cancelId, long quoteLineId) {
        return new PaymentCancelItem(cancelId, quoteLineId);
    }

    public long cancelId() {
        return cancelId;
    }

    public long quoteLineId() {
        return quoteLineId;
    }

    public void complete() {
        this.completedLineId = quoteLineId;
    }
}
