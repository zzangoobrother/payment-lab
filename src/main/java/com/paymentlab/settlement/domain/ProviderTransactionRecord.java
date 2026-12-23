package com.paymentlab.settlement.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 결제사 거래 내역 파일의 행 하나(설계 5.4). 적재 뒤 수정하지 않는다. */
@Entity
@Table(name = "provider_transaction_record")
public class ProviderTransactionRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false, length = 16)
    private String provider;

    /** AUTH 또는 CANCEL */
    @Column(nullable = false, updatable = false, length = 8)
    private String kind;

    @Column(name = "ext_tx_id", nullable = false, updatable = false, length = 64)
    private String extTxId;

    @Column(name = "merchant_request_id", nullable = false, updatable = false, length = 64)
    private String merchantRequestId;

    @Column(name = "original_ext_tx_id", updatable = false, length = 64)
    private String originalExtTxId;

    @Column(nullable = false, updatable = false)
    private Money amount;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Column(name = "business_date", nullable = false, updatable = false)
    private LocalDate businessDate;

    @Column(name = "import_file_id", nullable = false, updatable = false)
    private long importFileId;

    @Column(name = "line_no", nullable = false, updatable = false)
    private int lineNo;

    protected ProviderTransactionRecord() {
    }

    public ProviderTransactionRecord(String provider, String kind, String extTxId, String merchantRequestId,
            String originalExtTxId, Money amount, Instant occurredAt, LocalDate businessDate, long importFileId,
            int lineNo) {
        this.provider = provider;
        this.kind = kind;
        this.extTxId = extTxId;
        this.merchantRequestId = merchantRequestId;
        this.originalExtTxId = originalExtTxId;
        this.amount = amount;
        this.occurredAt = occurredAt.truncatedTo(ChronoUnit.MICROS);
        this.businessDate = businessDate;
        this.importFileId = importFileId;
        this.lineNo = lineNo;
    }

    /** 이 파일의 이 줄이 넣은 행이면 true. */
    public boolean isFrom(long importFileId, int lineNo) {
        return this.importFileId == importFileId && this.lineNo == lineNo;
    }

    /** 유일 키와 금액을 뺀 업무 필드 중 값이 다른 것의 이름. 시각은 저장 정밀도로 비교한다. */
    public List<String> differingFields(String merchantRequestId, String originalExtTxId, Instant occurredAt,
            LocalDate businessDate) {
        List<String> names = new ArrayList<>();
        if (!this.merchantRequestId.equals(merchantRequestId)) {
            names.add("merchantRequestId");
        }
        if (!Objects.equals(this.originalExtTxId, originalExtTxId)) {
            names.add("originalExtTxId");
        }
        if (!this.occurredAt.equals(occurredAt.truncatedTo(ChronoUnit.MICROS))) {
            names.add("occurredAt");
        }
        if (!this.businessDate.equals(businessDate)) {
            names.add("businessDate");
        }
        return names;
    }

    public Long id() {
        return id;
    }

    public String provider() {
        return provider;
    }

    public String kind() {
        return kind;
    }

    public String extTxId() {
        return extTxId;
    }

    public String merchantRequestId() {
        return merchantRequestId;
    }

    public String originalExtTxId() {
        return originalExtTxId;
    }

    public Money amount() {
        return amount;
    }

    public Instant occurredAt() {
        return occurredAt;
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public long importFileId() {
        return importFileId;
    }

    public int lineNo() {
        return lineNo;
    }
}
