package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReconciliationIssueRepository extends JpaRepository<ReconciliationIssue, Long> {

    Optional<ReconciliationIssue> findByStageAndSourceRefAndIssueType(IssueStage stage, String sourceRef,
            IssueType issueType);

    /** 조회용. 한 원천의 이슈를 처음 만든 순으로 준다. */
    List<ReconciliationIssue> findByStageAndSourceRefOrderById(IssueStage stage, String sourceRef);

    /** 조회용. 한 원천의 이슈 중 그 상태가 아닌 것의 수. */
    long countByStageAndSourceRefAndStatusNot(IssueStage stage, String sourceRef, IssueStatus status);

    /** 열린(WAITING, OPEN) 이슈 중 excluded 유형을 뺀 것. */
    @Query("select i from ReconciliationIssue i"
            + " where i.status in (com.paymentlab.settlement.domain.IssueStatus.WAITING,"
            + " com.paymentlab.settlement.domain.IssueStatus.OPEN)"
            + " and i.issueType <> :excluded order by i.id")
    List<ReconciliationIssue> findOpenExcluding(@Param("excluded") IssueType excluded);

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
