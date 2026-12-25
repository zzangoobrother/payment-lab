package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.IssueClosure;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface IssueClosureRepository extends JpaRepository<IssueClosure, Long> {

    /** 이슈들의 종결 기록을 오래된 것부터 준다. */
    List<IssueClosure> findByIssueIdInOrderById(Collection<Long> issueIds);
}
