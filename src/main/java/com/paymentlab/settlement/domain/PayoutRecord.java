package com.paymentlab.settlement.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 결제사 지급 예정 파일의 행 하나(설계 5.4). 지급 그룹마다 하나이며 적재 뒤 수정하지 않는다. */
@Entity
@Table(name = "payout_record")
public class PayoutRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false, length = 16)
    private String provider;

    @Column(name = "payout_group_id", nullable = false, updatable = false, length = 64)
    private String payoutGroupId;

    @Column(name = "merchant_id", nullable = false, updatable = false, length = 32)
    private String merchantId;

    /** 매입 영업일 */
    @Column(name = "business_date", nullable = false, updatable = false)
    private LocalDate businessDate;

    @Column(name = "expected_date", nullable = false, updatable = false)
    private LocalDate expectedDate;

    /** 지급 순액. 환불이 더 크면 음수다. */
    @Column(name = "net_amount", nullable = false, updatable = false)
    private long netAmount;

    @Column(name = "fee_amount", nullable = false, updatable = false)
    private Money feeAmount;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, updatable = false, length = 3)
    private String currency;

    /** SCHEDULED 또는 HELD */
    @Column(nullable = false, updatable = false, length = 16)
    private String status;

    @Column(name = "import_file_id", nullable = false, updatable = false)
    private long importFileId;

    @Column(name = "line_no", nullable = false, updatable = false)
    private int lineNo;

    protected PayoutRecord() {
    }

    public PayoutRecord(String provider, String payoutGroupId, String merchantId, LocalDate businessDate,
            LocalDate expectedDate, long netAmount, Money feeAmount, String currency, String status,
            long importFileId, int lineNo) {
        this.provider = provider;
        this.payoutGroupId = payoutGroupId;
        this.merchantId = merchantId;
        this.businessDate = businessDate;
        this.expectedDate = expectedDate;
        this.netAmount = netAmount;
        this.feeAmount = feeAmount;
        this.currency = currency;
        this.status = status;
        this.importFileId = importFileId;
        this.lineNo = lineNo;
    }

    /** 이 파일의 이 줄이 넣은 행이면 true. */
    public boolean isFrom(long importFileId, int lineNo) {
        return this.importFileId == importFileId && this.lineNo == lineNo;
    }

    /** 유일 키와 순액을 뺀 업무 필드 중 값이 다른 것의 이름. */
    public List<String> differingFields(String merchantId, LocalDate businessDate, LocalDate expectedDate,
            Money feeAmount, String currency, String status) {
        List<String> names = new ArrayList<>();
        if (!this.merchantId.equals(merchantId)) {
            names.add("merchantId");
        }
        if (!this.businessDate.equals(businessDate)) {
            names.add("businessDate");
        }
        if (!this.expectedDate.equals(expectedDate)) {
            names.add("expectedDate");
        }
        if (!this.feeAmount.equals(feeAmount)) {
            names.add("feeAmount");
        }
        if (!this.currency.equals(currency)) {
            names.add("currency");
        }
        if (!this.status.equals(status)) {
            names.add("status");
        }
        return names;
    }

    public Long id() {
        return id;
    }

    public String provider() {
        return provider;
    }

    public String payoutGroupId() {
        return payoutGroupId;
    }

    public String merchantId() {
        return merchantId;
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public LocalDate expectedDate() {
        return expectedDate;
    }

    public long netAmount() {
        return netAmount;
    }

    public Money feeAmount() {
        return feeAmount;
    }

    public String currency() {
        return currency;
    }

    public String status() {
        return status;
    }

    public long importFileId() {
        return importFileId;
    }

    public int lineNo() {
        return lineNo;
    }
}
