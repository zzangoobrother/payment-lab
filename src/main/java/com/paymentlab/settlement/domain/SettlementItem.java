package com.paymentlab.settlement.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 회차에 들어간 항목 하나(4c 설계 5.4). 지급 그룹의 값이거나 조정의 사본이다. 삽입만 한다.
 */
@Entity
@Table(name = "settlement_item")
public class SettlementItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "run_id", nullable = false, updatable = false)
    private long runId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16, updatable = false)
    private TargetKind kind;

    @Column(name = "source_ref", nullable = false, length = 400, updatable = false)
    private String sourceRef;

    /** 조정 항목은 대상 그룹의 키다. */
    @Column(nullable = false, length = 16, updatable = false)
    private String provider;

    @Column(name = "payout_group_id", nullable = false, length = 64, updatable = false)
    private String payoutGroupId;

    /** 여기부터 closedIssueCount까지는 그룹 항목에만 있다. */
    @Column(name = "expected_date", updatable = false)
    private LocalDate expectedDate;

    @Column(name = "payout_status", length = 16, updatable = false)
    private String payoutStatus;

    @Column(name = "purchase_sum", updatable = false)
    private Long purchaseSum;

    @Column(name = "refund_sum", updatable = false)
    private Long refundSum;

    @Column(name = "our_net", updatable = false)
    private Long ourNet;

    @Column(name = "policy_version", length = 32, updatable = false)
    private String policyVersion;

    @Column(name = "fee_rate", precision = 7, scale = 6, updatable = false)
    private BigDecimal feeRate;

    @Column(name = "our_fee", updatable = false)
    private Long ourFee;

    @Column(name = "payout_net", updatable = false)
    private Long payoutNet;

    @Column(name = "payout_fee", updatable = false)
    private Long payoutFee;

    @Column(name = "payout_gross", updatable = false)
    private Long payoutGross;

    @Column(name = "expected_deposit", updatable = false)
    private Long expectedDeposit;

    @Column(name = "closed_issue_count", updatable = false)
    private Integer closedIssueCount;

    /** 여기부터 reason까지는 조정 항목에만 있다. */
    @Column(name = "adjustment_id", updatable = false)
    private Long adjustmentId;

    @Column(name = "adjustment_ref", length = 64, updatable = false)
    private String adjustmentRef;

    @Column(name = "external_acquisition_id", length = 64, updatable = false)
    private String externalAcquisitionId;

    @Column(updatable = false)
    private Long amount;

    @Column(length = 200, updatable = false)
    private String reason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected SettlementItem() {
    }

    private SettlementItem(long runId, TargetKind kind, String sourceRef, String provider, String payoutGroupId,
            Instant now) {
        this.runId = runId;
        this.kind = kind;
        this.sourceRef = sourceRef;
        this.provider = provider;
        this.payoutGroupId = payoutGroupId;
        this.createdAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    /** 그룹 항목에 적는 값. payoutNet·payoutFee는 지급 예정 행의 값이다. */
    public record GroupValues(String provider, String payoutGroupId, LocalDate expectedDate, String payoutStatus,
            Long purchaseSum, Long refundSum, Long ourNet, String policyVersion, BigDecimal feeRate, Long ourFee,
            Long payoutNet, Long payoutFee, Long payoutGross, Long expectedDeposit, int closedIssueCount) {
    }

    public static SettlementItem group(long runId, GroupValues values, Instant now) {
        SettlementItem item = new SettlementItem(runId, TargetKind.GROUP,
                SourceRef.of("PAYOUT", values.provider(), values.payoutGroupId()), values.provider(),
                values.payoutGroupId(), now);
        item.expectedDate = values.expectedDate();
        item.payoutStatus = values.payoutStatus();
        item.purchaseSum = values.purchaseSum();
        item.refundSum = values.refundSum();
        item.ourNet = values.ourNet();
        item.policyVersion = values.policyVersion();
        item.feeRate = values.feeRate();
        item.ourFee = values.ourFee();
        item.payoutNet = values.payoutNet();
        item.payoutFee = values.payoutFee();
        item.payoutGross = values.payoutGross();
        item.expectedDeposit = values.expectedDeposit();
        item.closedIssueCount = values.closedIssueCount();
        return item;
    }

    /**
     * @param provider                    대상 그룹의 결제사
     * @param targetExternalAcquisitionId 조정이 구성 거래 하나를 가리키면 그 외부 매입 ID, 아니면 null
     */
    public static SettlementItem adjustment(long runId, SettlementAdjustment adjustment, String provider,
            String payoutGroupId, String targetExternalAcquisitionId, Instant now) {
        SettlementItem item = new SettlementItem(runId, TargetKind.ADJUSTMENT,
                SourceRef.of("ADJ", adjustment.adjustmentRef()), provider, payoutGroupId, now);
        item.adjustmentId = adjustment.id();
        item.adjustmentRef = adjustment.adjustmentRef();
        item.externalAcquisitionId = targetExternalAcquisitionId;
        item.amount = adjustment.amount();
        item.reason = adjustment.reason();
        return item;
    }

    public Long id() {
        return id;
    }

    public long runId() {
        return runId;
    }

    public TargetKind kind() {
        return kind;
    }

    public String sourceRef() {
        return sourceRef;
    }

    public String provider() {
        return provider;
    }

    public String payoutGroupId() {
        return payoutGroupId;
    }

    public LocalDate expectedDate() {
        return expectedDate;
    }

    public String payoutStatus() {
        return payoutStatus;
    }

    public Long purchaseSum() {
        return purchaseSum;
    }

    public Long refundSum() {
        return refundSum;
    }

    public Long ourNet() {
        return ourNet;
    }

    public String policyVersion() {
        return policyVersion;
    }

    public BigDecimal feeRate() {
        return feeRate;
    }

    public Long ourFee() {
        return ourFee;
    }

    public Long payoutNet() {
        return payoutNet;
    }

    public Long payoutFee() {
        return payoutFee;
    }

    public Long payoutGross() {
        return payoutGross;
    }

    public Long expectedDeposit() {
        return expectedDeposit;
    }

    public Integer closedIssueCount() {
        return closedIssueCount;
    }

    public Long adjustmentId() {
        return adjustmentId;
    }

    public String adjustmentRef() {
        return adjustmentRef;
    }

    public String externalAcquisitionId() {
        return externalAcquisitionId;
    }

    public Long amount() {
        return amount;
    }

    public String reason() {
        return reason;
    }

    public Instant createdAt() {
        return createdAt;
    }
}
