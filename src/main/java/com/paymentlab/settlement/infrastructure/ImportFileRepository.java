package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.Completeness;
import com.paymentlab.settlement.domain.ImportFile;
import com.paymentlab.settlement.domain.ImportFileStatus;
import com.paymentlab.settlement.domain.SourceType;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface ImportFileRepository extends JpaRepository<ImportFile, Long> {

    /** 원본과 함께 행을 만든다. 엔티티가 content를 매핑하지 않으므로 save 대신 이것을 쓴다. */
    @Modifying
    @Query(value = """
            INSERT INTO import_file (source_type, source, business_date, content_hash, content, row_count,
                inserted_count, duplicate_count, conflict_count, status, reject_reason, completeness, imported_by,
                created_at)
            VALUES (:sourceType, :source, :businessDate, :contentHash, :content, :rowCount,
                0, 0, 0, :status, :rejectReason, :completeness, :importedBy, :createdAt)""", nativeQuery = true)
    void insert(@Param("sourceType") String sourceType, @Param("source") String source,
            @Param("businessDate") LocalDate businessDate, @Param("contentHash") String contentHash,
            @Param("content") byte[] content, @Param("rowCount") int rowCount, @Param("status") String status,
            @Param("rejectReason") String rejectReason, @Param("completeness") String completeness,
            @Param("importedBy") String importedBy, @Param("createdAt") Instant createdAt);

    /** 조회용. null인 조건은 적용하지 않으며 최근에 만든 순이다. */
    @Query("select f from ImportFile f where (:sourceType is null or f.sourceType = :sourceType)"
            + " and (:source is null or f.source = :source)"
            + " and (:businessDate is null or f.businessDate = :businessDate)"
            + " and (:status is null or f.status = :status)"
            + " order by f.id desc")
    Page<ImportFile> search(@Param("sourceType") SourceType type, @Param("source") String source,
            @Param("businessDate") LocalDate businessDate, @Param("status") ImportFileStatus status,
            Pageable pageable);

    @Query(value = "SELECT content FROM import_file WHERE id = :id", nativeQuery = true)
    byte[] findContentById(@Param("id") long id);

    Optional<ImportFile> findBySourceTypeAndSourceAndBusinessDateAndContentHash(SourceType sourceType,
            String source, LocalDate businessDate, String contentHash);

    /** 끝내지 못한 파일의 id. 오래된 것부터다. */
    @Query("select f.id from ImportFile f where f.sourceType = :sourceType and f.source = :source"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADING order by f.id")
    List<Long> findLoadingIds(@Param("sourceType") SourceType sourceType, @Param("source") String source);

    /** 그 영업일에 가장 먼저 LOADED가 된 파일. */
    default Optional<Long> findFirstLoadedId(SourceType type, String source, LocalDate businessDate) {
        return findLoadedIds(type, source, businessDate).stream().findFirst();
    }

    /** 그 영업일에 그 최종본 표시의 LOADED 파일이 있는지. */
    @Query("select count(f) > 0 from ImportFile f where f.sourceType = :sourceType and f.source = :source"
            + " and f.businessDate = :businessDate and f.completeness = :completeness"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED")
    boolean existsLoaded(@Param("sourceType") SourceType type, @Param("source") String source,
            @Param("businessDate") LocalDate businessDate, @Param("completeness") Completeness completeness);

    @Query("select f.id from ImportFile f where f.sourceType = :sourceType and f.source = :source"
            + " and f.businessDate = :businessDate"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " order by f.completedAt, f.id")
    List<Long> findLoadedIds(@Param("sourceType") SourceType sourceType, @Param("source") String source,
            @Param("businessDate") LocalDate businessDate);

    @Query("select f from ImportFile f where f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and f.reconciledAt is null order by f.id")
    List<ImportFile> findLoadedUnreconciled();

    /** 대사의 종료 트랜잭션 안에서만 부른다. 그 트랜잭션은 실행 소유를 먼저 확인한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    @Modifying
    @Query("update ImportFile f set f.reconciledAt = :now where f.id in :ids")
    void markReconciled(@Param("ids") Collection<Long> ids, @Param("now") Instant now);
}
