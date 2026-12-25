package com.paymentlab.settlement.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 그룹 항목의 구성 거래 하나(4c 설계 5.4). 순매입액에 들어가지 않은 것도 남긴다. 삽입만 한다.
 */
@Entity
@Table(name = "settlement_item_line")
public class SettlementItemLine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "item_id", nullable = false, updatable = false)
    private long itemId;

    @Column(name = "external_acquisition_id", nullable = false, length = 64, updatable = false)
    private String externalAcquisitionId;

    @Column(name = "request_id", nullable = false, length = 64, updatable = false)
    private String requestId;

    @Column(nullable = false, length = 16, updatable = false)
    private String kind;

    @Column(name = "result_amount", nullable = false, updatable = false)
    private long resultAmount;

    /** 여기부터 paymentId까지는 대응 청구가 있을 때만 있다. */
    @Column(name = "request_amount", updatable = false)
    private Long requestAmount;

    @Column(name = "payment_entry_id", updatable = false)
    private Long paymentEntryId;

    @Column(name = "payment_id", updatable = false)
    private Long paymentId;

    @Column(nullable = false, updatable = false)
    private boolean counted;

    @Column(length = 32, updatable = false)
    private String exclusion;

    @Column(name = "acquisition_record_id", nullable = false, updatable = false)
    private long acquisitionRecordId;

    protected SettlementItemLine() {
    }

    private SettlementItemLine(long itemId, Values values) {
        this.itemId = itemId;
        this.externalAcquisitionId = values.externalAcquisitionId();
        this.requestId = values.requestId();
        this.kind = values.kind();
        this.resultAmount = values.resultAmount();
        this.requestAmount = values.requestAmount();
        this.paymentEntryId = values.paymentEntryId();
        this.paymentId = values.paymentId();
        this.counted = values.counted();
        this.exclusion = values.exclusion();
        this.acquisitionRecordId = values.acquisitionRecordId();
    }

    /**
     * @param counted   순매입액에 들어갔는지
     * @param exclusion 빠진 사유. 들어갔으면 null
     */
    public record Values(String externalAcquisitionId, String requestId, String kind, long resultAmount,
            Long requestAmount, Long paymentEntryId, Long paymentId, boolean counted, String exclusion,
            long acquisitionRecordId) {
    }

    public static SettlementItemLine of(long itemId, Values values) {
        return new SettlementItemLine(itemId, values);
    }

    public Long id() {
        return id;
    }

    public long itemId() {
        return itemId;
    }

    public String externalAcquisitionId() {
        return externalAcquisitionId;
    }

    public String requestId() {
        return requestId;
    }

    public String kind() {
        return kind;
    }

    public long resultAmount() {
        return resultAmount;
    }

    public Long requestAmount() {
        return requestAmount;
    }

    public Long paymentEntryId() {
        return paymentEntryId;
    }

    public Long paymentId() {
        return paymentId;
    }

    public boolean counted() {
        return counted;
    }

    public String exclusion() {
        return exclusion;
    }

    public long acquisitionRecordId() {
        return acquisitionRecordId;
    }
}
