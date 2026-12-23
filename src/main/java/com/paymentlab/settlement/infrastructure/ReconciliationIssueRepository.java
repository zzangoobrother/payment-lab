package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReconciliationIssueRepository extends JpaRepository<ReconciliationIssue, Long> {

    Optional<ReconciliationIssue> findByStageAndSourceRefAndIssueType(IssueStage stage, String sourceRef,
            IssueType issueType);

    /** 열린(WAITING, OPEN) 이슈 중 excluded 유형을 뺀 것. */
    @Query("select i from ReconciliationIssue i"
            + " where i.status in (com.paymentlab.settlement.domain.IssueStatus.WAITING,"
            + " com.paymentlab.settlement.domain.IssueStatus.OPEN)"
            + " and i.issueType <> :excluded order by i.id")
    List<ReconciliationIssue> findOpenExcluding(@Param("excluded") IssueType excluded);
}
