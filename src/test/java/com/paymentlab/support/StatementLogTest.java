package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

/** 문장 수를 세는 테스트들이 기대는 기록기 자체를 확인한다. 놓치는 문장이 있으면 "수가 같다"는 단언은 그냥 통과한다. */
@Import(StatementLog.class)
class StatementLogTest extends IntegrationTest {

    private static final String JDBC_SQL = "SELECT COUNT(*) FROM orders";

    @Autowired
    StatementLog statements;
    @Autowired
    ReconciliationIssueRepository issues;

    private void jdbcQuery() {
        jdbcTemplate.queryForObject(JDBC_SQL, Long.class);
    }

    @Test
    void recordsJpaQueryJdbcQueryAndJpaSave() {
        ReconciliationIssue issue = ReconciliationIssue.raise(IssueStage.ACQUISITION, "ENTRY:1",
                IssueType.NOT_ACQUIRED, new Verdict.Raise(IssueStatus.OPEN, null, null, null, "A", null),
                LocalDate.of(2026, 12, 16), testTime.now());

        List<String> saved = statements.capture(() -> issues.save(issue));
        List<String> found = statements.capture(() -> issues.findAll());
        List<String> queried = statements.capture(this::jdbcQuery);

        assertThat(saved).singleElement().asString().containsIgnoringCase("insert into reconciliation_issue");
        assertThat(found).singleElement().asString().containsIgnoringCase("from reconciliation_issue");
        assertThat(queried).containsExactly(JDBC_SQL);
    }

    @Test
    void ignoresOtherThreadsAndStatementsOutsideCapture() {
        jdbcQuery();

        List<String> captured = statements.capture(() -> CompletableFuture.runAsync(this::jdbcQuery).join());
        List<String> own = statements.capture(this::jdbcQuery);
        jdbcQuery();

        assertThat(captured).isEmpty();
        assertThat(own).containsExactly(JDBC_SQL);
    }

    @Test
    void longestInListTakesTheLongerList() {
        List<String> sent = statements.capture(() -> jdbcTemplate.queryForList(
                "SELECT id FROM orders WHERE id IN (?,?) OR member_id in (?, ?, ?)", Long.class, 1, 2, 3, 4, 5));

        assertThat(StatementLog.longestInList(sent)).isEqualTo(3);
    }
}
