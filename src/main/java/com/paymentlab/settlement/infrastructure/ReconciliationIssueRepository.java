package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.hibernate.jpa.HibernateHints;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

public interface ReconciliationIssueRepository extends JpaRepository<ReconciliationIssue, Long> {

    Optional<ReconciliationIssue> findByStageAndSourceRefAndIssueType(IssueStage stage, String sourceRef,
            IssueType issueType);

    /** 대사가 한 묶음의 기존 이슈를 읽는다. 순서는 정하지 않는다. sourceRefs는 {@link SqlBatches#SIZE}개까지다. */
    default List<ReconciliationIssue> findByStageAndSourceRefIn(IssueStage stage, Collection<String> sourceRefs) {
        return findByStageNameAndSourceRefs(stage.name(), sourceRefs);
    }

    /**
     * {@link #findByStageAndSourceRefIn}의 조회. 인덱스를 정하려고 native다({@link SqlBatches}). 공간 힌트가 있어
     * 파생 조회처럼 이 테이블의 변경만 flush한다.
     */
    @Query(value = "select * from reconciliation_issue force index (uk_reconciliation_issue)"
            + " where stage = :stage and source_ref in (:sourceRefs)", nativeQuery = true)
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "reconciliation_issue"))
    List<ReconciliationIssue> findByStageNameAndSourceRefs(@Param("stage") String stage,
            @Param("sourceRefs") Collection<String> sourceRefs);

    /** 조회용. 한 원천의 이슈를 처음 만든 순으로 준다. */
    List<ReconciliationIssue> findByStageAndSourceRefOrderById(IssueStage stage, String sourceRef);

    /** 조회용. 한 원천의 이슈 중 그 상태들인 것의 수. */
    long countByStageAndSourceRefAndStatusIn(IssueStage stage, String sourceRef, Collection<IssueStatus> statuses);

    /**
     * 대사가 다시 평가할 이슈(열린 것과 수동 종결한 것) 중 excluded 유형을 뺀 것. 수동 종결한 이슈도 금액이 달라지면
     * 다시 열어야 하므로 평가한다(4c 설계 5.6).
     */
    @Query("select i from ReconciliationIssue i"
            + " where i.status in (com.paymentlab.settlement.domain.IssueStatus.WAITING,"
            + " com.paymentlab.settlement.domain.IssueStatus.OPEN,"
            + " com.paymentlab.settlement.domain.IssueStatus.CLOSED)"
            + " and i.issueType <> :excluded order by i.id")
    List<ReconciliationIssue> findReevaluatedExcluding(@Param("excluded") IssueType excluded);

    /** 수동 종결이 상태를 확인하고 바꾸는 동안 행을 잠근다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from ReconciliationIssue i where i.id = :id")
    Optional<ReconciliationIssue> findForUpdateById(@Param("id") long id);

    /**
     * 조회용. types 밖의 유형은 빼고, null인 조건은 적용하지 않는다. from, to는 business_date의 양 끝을 포함하며
     * id 내림차순이다.
     */
    @Query("select i from ReconciliationIssue i"
            + " where i.issueType in :types"
            + " and (:stage is null or i.stage = :stage)"
            + " and (:issueType is null or i.issueType = :issueType)"
            + " and (:status is null or i.status = :status)"
            + " and (:provider is null or i.provider = :provider)"
            + " and (:from is null or i.businessDate >= :from)"
            + " and (:to is null or i.businessDate <= :to)"
            + " order by i.id desc")
    Page<ReconciliationIssue> search(@Param("stage") IssueStage stage, @Param("issueType") IssueType issueType,
            @Param("types") Collection<IssueType> types, @Param("status") IssueStatus status,
            @Param("provider") String provider, @Param("from") LocalDate from, @Param("to") LocalDate to,
            Pageable pageable);
}
