package com.paymentlab.settlement.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** 결제사 매입 결과 파일의 행 하나(설계 5.4). 적재 뒤 수정하지 않는다. */
@Entity
@Table(name = "acquisition_record")
public class AcquisitionRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, updatable = false, length = 16)
    private String provider;

    @Column(name = "external_acquisition_id", nullable = false, updatable = false, length = 64)
    private String externalAcquisitionId;

    @Column(name = "request_id", nullable = false, updatable = false, length = 64)
    private String requestId;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, updatable = false, length = 16)
    private AcquisitionKind kind;

    @Column(nullable = false, updatable = false)
    private Money amount;

    /** ACQUIRED 또는 REJECTED */
    @Column(nullable = false, updatable = false, length = 16)
    private String status;

    @Column(name = "reject_code", updatable = false, length = 64)
    private String rejectCode;

    @Column(name = "acquired_at", nullable = false, updatable = false)
    private Instant acquiredAt;

    /** 매입 영업일 */
    @Column(name = "business_date", nullable = false, updatable = false)
    private LocalDate businessDate;

    /** 이 결과를 적재할 때 청구를 아직 한 번도 보내지 않았으면 true. 삽입할 때 한 번 정한다. */
    @Column(name = "preceded_submission", nullable = false, updatable = false)
    private boolean precededSubmission;

    /** 결제사가 알려 준 원승인 거래 ID. V10 이전에 적재한 행은 null이다. */
    @Column(name = "original_ext_tx_id", updatable = false, length = 64)
    private String originalExtTxId;

    /** 지급 그룹 ID. ACQUIRED에만 있고, V10 이전에 적재한 행은 null이다. */
    @Column(name = "payout_group_id", updatable = false, length = 64)
    private String payoutGroupId;

    @Column(name = "import_file_id", nullable = false, updatable = false)
    private long importFileId;

    @Column(name = "line_no", nullable = false, updatable = false)
    private int lineNo;

    protected AcquisitionRecord() {
    }

    public AcquisitionRecord(String provider, String externalAcquisitionId, String requestId, AcquisitionKind kind,
            Money amount, String status, String rejectCode, Instant acquiredAt, LocalDate businessDate,
            boolean precededSubmission, String originalExtTxId, String payoutGroupId, long importFileId,
            int lineNo) {
        this.provider = provider;
        this.externalAcquisitionId = externalAcquisitionId;
        this.requestId = requestId;
        this.kind = kind;
        this.amount = amount;
        this.status = status;
        this.rejectCode = rejectCode;
        this.acquiredAt = acquiredAt.truncatedTo(ChronoUnit.MICROS);
        this.businessDate = businessDate;
        this.precededSubmission = precededSubmission;
        this.originalExtTxId = originalExtTxId;
        this.payoutGroupId = payoutGroupId;
        this.importFileId = importFileId;
        this.lineNo = lineNo;
    }

    /** 이 파일의 이 줄이 넣은 행이면 true. */
    public boolean isFrom(long importFileId, int lineNo) {
        return this.importFileId == importFileId && this.lineNo == lineNo;
    }

    /** 유일 키와 금액을 뺀 업무 필드 중 값이 다른 것의 이름. 시각은 저장 정밀도로 비교한다. */
    public List<String> differingFields(String requestId, AcquisitionKind kind, String status, String rejectCode,
            Instant acquiredAt, LocalDate businessDate, String originalExtTxId, String payoutGroupId) {
        List<String> names = new ArrayList<>();
        if (!this.requestId.equals(requestId)) {
            names.add("requestId");
        }
        if (this.kind != kind) {
            names.add("kind");
        }
        if (!this.status.equals(status)) {
            names.add("status");
        }
        if (!Objects.equals(this.rejectCode, rejectCode)) {
            names.add("rejectCode");
        }
        if (!this.acquiredAt.equals(acquiredAt.truncatedTo(ChronoUnit.MICROS))) {
            names.add("acquiredAt");
        }
        if (!this.businessDate.equals(businessDate)) {
            names.add("businessDate");
        }
        if (!Objects.equals(this.originalExtTxId, originalExtTxId)) {
            names.add("originalExtTxId");
        }
        if (!Objects.equals(this.payoutGroupId, payoutGroupId)) {
            names.add("payoutGroupId");
        }
        return names;
    }

    public Long id() {
        return id;
    }

    public String provider() {
        return provider;
    }

    public String externalAcquisitionId() {
        return externalAcquisitionId;
    }

    public String requestId() {
        return requestId;
    }

    public AcquisitionKind kind() {
        return kind;
    }

    public Money amount() {
        return amount;
    }

    public String status() {
        return status;
    }

    public String rejectCode() {
        return rejectCode;
    }

    public Instant acquiredAt() {
        return acquiredAt;
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public boolean precededSubmission() {
        return precededSubmission;
    }

    public String originalExtTxId() {
        return originalExtTxId;
    }

    public String payoutGroupId() {
        return payoutGroupId;
    }

    public long importFileId() {
        return importFileId;
    }

    public int lineNo() {
        return lineNo;
    }
}
