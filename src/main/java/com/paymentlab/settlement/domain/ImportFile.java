package com.paymentlab.settlement.domain;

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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 적재한 원천 파일(설계 5.5). 원본 바이트(content)는 조회 때 딸려 오지 않도록 매핑하지 않는다.
 * 행은 ImportFileRepository.insert가 만들고, 원본은 findContentById로만 읽는다.
 */
@Entity
@Table(name = "import_file")
public class ImportFile {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(name = "source_type", nullable = false, length = 16)
    private SourceType sourceType;

    @Column(nullable = false, length = 64)
    private String source;

    @Column(name = "business_date", nullable = false)
    private LocalDate businessDate;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "content_hash", nullable = false, length = 64)
    private String contentHash;

    @Column(name = "row_count", nullable = false)
    private int rowCount;

    @Column(name = "inserted_count", nullable = false)
    private int insertedCount;

    @Column(name = "duplicate_count", nullable = false)
    private int duplicateCount;

    @Column(name = "conflict_count", nullable = false)
    private int conflictCount;

    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(nullable = false, length = 16)
    private ImportFileStatus status;

    /** REJECTED 파일은 머리행을 읽지 못했을 수 있어 비어 있다. */
    @Enumerated(EnumType.STRING)
    @JdbcTypeCode(SqlTypes.VARCHAR)
    @Column(length = 8)
    private Completeness completeness;

    @Column(name = "reject_reason", length = 64)
    private String rejectReason;

    @Column(name = "imported_by", nullable = false, length = 64)
    private String importedBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "reconciled_at")
    private Instant reconciledAt;

    /** 이 바이트를 결제사에서 내려받은 마지막 시각. 업로드로만 들어온 파일은 비어 있다. */
    @Column(name = "downloaded_at")
    private Instant downloadedAt;

    protected ImportFile() {
    }

    /** 중단된 파일을 처음부터 다시 훑기 전에 건수를 되돌린다. */
    public void resetCounts() {
        insertedCount = 0;
        duplicateCount = 0;
        conflictCount = 0;
    }

    public void addCounts(int inserted, int duplicates, int conflicts) {
        insertedCount += inserted;
        duplicateCount += duplicates;
        conflictCount += conflicts;
    }

    public void markLoaded(Instant now) {
        if (status != ImportFileStatus.LOADING) {
            throw new IllegalStateException("LOADING 파일만 LOADED로 바꿉니다: id=" + id + ", status=" + status);
        }
        status = ImportFileStatus.LOADED;
        rejectReason = null;
        completedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    public void markDownloaded(Instant now) {
        downloadedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    /** 저장해 둔 원본을 지금의 규칙으로 읽을 수 없어 끝내지 못한 사유. 상태는 LOADING 그대로다. */
    public void noteStuck(String rejectReason) {
        requireReason(rejectReason);
        requireStatus(ImportFileStatus.LOADING, "LOADING 파일에만 사유를 적습니다");
        this.rejectReason = rejectReason;
    }

    /** 중단된 파일을 거부로 돌린다. 넣어 둔 원천 레코드는 호출자가 같은 트랜잭션에서 지운다. */
    public void reject(String rejectReason) {
        requireReason(rejectReason);
        requireStatus(ImportFileStatus.LOADING, "LOADING 파일만 REJECTED로 바꿉니다");
        status = ImportFileStatus.REJECTED;
        this.rejectReason = rejectReason;
        completeness = null;
        rowCount = 0;
        resetCounts();
    }

    /** 거부했던 파일을 다시 적재하려고 LOADING으로 돌린다. */
    public void reopenForLoad(Completeness completeness, int rowCount) {
        requireStatus(ImportFileStatus.REJECTED, "REJECTED 파일만 다시 엽니다");
        status = ImportFileStatus.LOADING;
        rejectReason = null;
        this.completeness = completeness;
        this.rowCount = rowCount;
    }

    public void changeRejectReason(String rejectReason) {
        requireReason(rejectReason);
        requireStatus(ImportFileStatus.REJECTED, "REJECTED 파일의 사유만 바꿉니다");
        this.rejectReason = rejectReason;
    }

    private void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("사유가 비어 있습니다: id=" + id);
        }
    }

    private void requireStatus(ImportFileStatus required, String message) {
        if (status != required) {
            throw new IllegalStateException(message + ": id=" + id + ", status=" + status);
        }
    }

    public Long id() {
        return id;
    }

    public SourceType sourceType() {
        return sourceType;
    }

    public String source() {
        return source;
    }

    public LocalDate businessDate() {
        return businessDate;
    }

    public String contentHash() {
        return contentHash;
    }

    public int rowCount() {
        return rowCount;
    }

    public int insertedCount() {
        return insertedCount;
    }

    public int duplicateCount() {
        return duplicateCount;
    }

    public int conflictCount() {
        return conflictCount;
    }

    public ImportFileStatus status() {
        return status;
    }

    public Completeness completeness() {
        return completeness;
    }

    public String rejectReason() {
        return rejectReason;
    }

    public String importedBy() {
        return importedBy;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant completedAt() {
        return completedAt;
    }

    public Instant reconciledAt() {
        return reconciledAt;
    }

    public Instant downloadedAt() {
        return downloadedAt;
    }
}
