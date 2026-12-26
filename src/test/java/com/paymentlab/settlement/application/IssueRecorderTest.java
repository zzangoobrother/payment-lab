package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.IssueClosureRepository;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 판정 결과를 이슈 행에 반영하는 규칙(설계 5.7 이슈의 수명)을 실제 MySQL로 검증한다. */
class IssueRecorderTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);
    private static final String REF = "AUTH:A:R-1";

    @Autowired
    IssueRecorder recorder;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    RunGuard guard;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    SettlementJobRunRepository runs;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    IssueCloseService closeService;
    @Autowired
    IssueClosureRepository closures;
    @MockitoSpyBean
    SettlementHooks hooks;

    private void inRun(Consumer<RunContext> body) {
        runner.run(new JobRequest(JobType.RECONCILE, DAY, "*", "ops", "테스트"), body);
    }

    private void apply(RunContext run, IssueType type, Verdict verdict) {
        recorder.apply(IssueStage.AUTHORIZATION, REF, Map.of(type, verdict), DAY, run);
    }

    private static Verdict.Raise open(String detail) {
        return raise(IssueStatus.OPEN, detail);
    }

    private static Verdict.Raise raise(IssueStatus status, String detail) {
        return new Verdict.Raise(status, 10_000L, 9_000L, detail, "A", 1L);
    }

    private ReconciliationIssue issueOf(IssueType type) {
        return issues.findByStageAndSourceRefAndIssueType(IssueStage.AUTHORIZATION, REF, type).orElseThrow();
    }

    @Test
    void raiseInsertsThenUpdatesKeepingFirstSeen() {
        Instant first = testTime.now();
        inRun(run -> {
            apply(run, IssueType.AMOUNT_MISMATCH, open("처음"));

            ReconciliationIssue inserted = issueOf(IssueType.AMOUNT_MISMATCH);
            assertThat(inserted.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(inserted.expectedAmount()).isEqualTo(10_000L);
            assertThat(inserted.actualAmount()).isEqualTo(9_000L);
            assertThat(inserted.difference()).isEqualTo(-1_000L);
            assertThat(inserted.firstSeenAt()).isEqualTo(first);
            assertThat(inserted.lastSeenAt()).isEqualTo(first);

            testTime.advance(Duration.ofHours(1));
            recorder.apply(IssueStage.AUTHORIZATION, REF, Map.of(IssueType.AMOUNT_MISMATCH,
                    new Verdict.Raise(IssueStatus.OPEN, null, 8_000L, "다시", "B", 2L)), NEXT_DAY, run);
        });

        assertThat(issues.count()).isEqualTo(1);
        ReconciliationIssue updated = issueOf(IssueType.AMOUNT_MISMATCH);
        assertThat(updated.firstSeenAt()).isEqualTo(first);
        assertThat(updated.lastSeenAt()).isEqualTo(first.plus(Duration.ofHours(1)));
        assertThat(updated.businessDate()).isEqualTo(DAY);
        assertThat(updated.detail()).isEqualTo("다시");
        assertThat(updated.expectedAmount()).isNull();
        assertThat(updated.actualAmount()).isEqualTo(8_000L);
        assertThat(updated.difference()).isNull();
        assertThat(updated.provider()).isEqualTo("B");
        assertThat(updated.paymentId()).isEqualTo(2L);
    }

    @Test
    void waitingBecomesOpenOnSameRow() {
        inRun(run -> {
            apply(run, IssueType.EXTERNAL_MISSING, raise(IssueStatus.WAITING, "대기"));
            long id = issueOf(IssueType.EXTERNAL_MISSING).id();
            apply(run, IssueType.EXTERNAL_MISSING, open("기한 경과"));

            assertThat(issueOf(IssueType.EXTERNAL_MISSING).id()).isEqualTo(id);
        });

        assertThat(issues.count()).isEqualTo(1);
        assertThat(issueOf(IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.OPEN);
    }

    @Test
    void clearResolvesOnlyOpenOrWaitingAndStoresResolutionRef() {
        Instant first = testTime.now();
        inRun(run -> {
            apply(run, IssueType.AMOUNT_MISMATCH, open("차이"));
            apply(run, IssueType.EXTERNAL_MISSING, raise(IssueStatus.WAITING, "대기"));
            recorder.apply(IssueStage.AUTHORIZATION, REF, Map.of(
                    IssueType.AMOUNT_MISMATCH, new Verdict.Clear("TX:1"),
                    IssueType.EXTERNAL_MISSING, new Verdict.Clear(null),
                    IssueType.INTERNAL_MISSING, new Verdict.Clear("TX:1")), DAY, run);

            testTime.advance(Duration.ofHours(1));
            apply(run, IssueType.AMOUNT_MISMATCH, new Verdict.Clear("TX:2"));
        });

        assertThat(issues.count()).isEqualTo(2);
        ReconciliationIssue mismatch = issueOf(IssueType.AMOUNT_MISMATCH);
        assertThat(mismatch.status()).isEqualTo(IssueStatus.RESOLVED);
        assertThat(mismatch.resolvedAt()).isEqualTo(first);
        assertThat(mismatch.resolutionRef()).isEqualTo("TX:1");
        ReconciliationIssue missing = issueOf(IssueType.EXTERNAL_MISSING);
        assertThat(missing.status()).isEqualTo(IssueStatus.RESOLVED);
        assertThat(missing.resolvedAt()).isEqualTo(first);
        assertThat(missing.resolutionRef()).isNull();
    }

    @Test
    void raiseAfterResolvedReopensSameRowAndClearsResolution() {
        inRun(run -> {
            apply(run, IssueType.AMOUNT_MISMATCH, open("처음"));
            apply(run, IssueType.AMOUNT_MISMATCH, new Verdict.Clear("TX:1"));
            long id = issueOf(IssueType.AMOUNT_MISMATCH).id();
            apply(run, IssueType.AMOUNT_MISMATCH, open("재발"));

            assertThat(issueOf(IssueType.AMOUNT_MISMATCH).id()).isEqualTo(id);
        });

        assertThat(issues.count()).isEqualTo(1);
        ReconciliationIssue reopened = issueOf(IssueType.AMOUNT_MISMATCH);
        assertThat(reopened.status()).isEqualTo(IssueStatus.OPEN);
        assertThat(reopened.resolvedAt()).isNull();
        assertThat(reopened.resolutionRef()).isNull();
    }

    @Test
    void absentTypeIsLeftUntouched() {
        Instant first = testTime.now();
        inRun(run -> {
            apply(run, IssueType.AMOUNT_MISMATCH, open("차이"));
            testTime.advance(Duration.ofHours(1));
            apply(run, IssueType.DUPLICATE_EXTERNAL, open("중복"));
        });

        ReconciliationIssue mismatch = issueOf(IssueType.AMOUNT_MISMATCH);
        assertThat(mismatch.status()).isEqualTo(IssueStatus.OPEN);
        assertThat(mismatch.lastSeenAt()).isEqualTo(first);
        assertThat(mismatch.detail()).isEqualTo("차이");
        assertThat(issues.findReevaluatedExcluding(IssueType.DUPLICATE_EXTERNAL))
                .extracting(ReconciliationIssue::issueType)
                .containsExactly(IssueType.AMOUNT_MISMATCH);
    }

    @Test
    void conflictIsInsertedOnce() {
        TransactionTemplate chunkTx = new TransactionTemplate(transactionManager);
        Instant first = testTime.now();
        runner.run(new JobRequest(JobType.IMPORT_TRANSACTIONS, DAY, "A", "ops", "테스트"), run -> {
            chunkTx.executeWithoutResult(status -> {
                guard.requireOwned(run);
                recorder.recordConflict(IssueStage.AUTHORIZATION, REF, 10_000L, 12_000L,
                        "금액", "A", DAY, run);
            });
            testTime.advance(Duration.ofHours(1));
            chunkTx.executeWithoutResult(status -> {
                guard.requireOwned(run);
                recorder.recordConflict(IssueStage.AUTHORIZATION, REF, 1L, 2L,
                        "다른 값", "B", NEXT_DAY, run);
            });
        });

        assertThat(issues.count()).isEqualTo(1);
        ReconciliationIssue conflict = issueOf(IssueType.SOURCE_CONFLICT);
        assertThat(conflict.status()).isEqualTo(IssueStatus.OPEN);
        assertThat(conflict.expectedAmount()).isEqualTo(10_000L);
        assertThat(conflict.actualAmount()).isEqualTo(12_000L);
        assertThat(conflict.difference()).isEqualTo(2_000L);
        assertThat(conflict.detail()).isEqualTo("금액");
        assertThat(conflict.provider()).isEqualTo("A");
        assertThat(conflict.paymentId()).isNull();
        assertThat(conflict.businessDate()).isEqualTo(DAY);
        assertThat(conflict.lastSeenAt()).isEqualTo(first);
    }

    @Test
    void conflictWithoutProviderIsStored() {
        TransactionTemplate chunkTx = new TransactionTemplate(transactionManager);
        runner.run(new JobRequest(JobType.IMPORT_TRANSACTIONS, DAY, "A", "ops", "테스트"),
                run -> chunkTx.executeWithoutResult(status -> {
                    guard.requireOwned(run);
                    recorder.recordConflict(IssueStage.AUTHORIZATION, REF, -30_000L, 0L, "금액", null, DAY, run);
                }));

        ReconciliationIssue conflict = issueOf(IssueType.SOURCE_CONFLICT);
        assertThat(conflict.provider()).isNull();
        assertThat(conflict.expectedAmount()).isEqualTo(-30_000L);
        assertThat(conflict.actualAmount()).isZero();
        assertThat(conflict.difference()).isEqualTo(30_000L);
    }

    private static final String OTHER_REF = "AUTH:A:R-2";

    private void seed(RunContext run) {
        apply(run, IssueType.AMOUNT_MISMATCH, open("처음"));
        apply(run, IssueType.EXTERNAL_MISSING, raise(IssueStatus.WAITING, "대기"));
        apply(run, IssueType.DUPLICATE_EXTERNAL, open("남는 것"));
    }

    /** 다시 발견, 해소, 새 이슈, 없는 이슈의 해소, 같은 원천이 다시 나오는 단위. */
    private static List<IssueRecorder.IssueUnit> mixedUnits() {
        Map<IssueType, Verdict> first = new EnumMap<>(IssueType.class);
        first.put(IssueType.AMOUNT_MISMATCH, open("다시"));
        first.put(IssueType.EXTERNAL_MISSING, new Verdict.Clear("TX:1"));
        first.put(IssueType.INTERNAL_MISSING, new Verdict.Clear("TX:1"));
        return List.of(new IssueRecorder.IssueUnit(REF, first),
                new IssueRecorder.IssueUnit(OTHER_REF, Map.of(IssueType.AMOUNT_MISMATCH, open("새것"))),
                new IssueRecorder.IssueUnit(OTHER_REF, Map.of(IssueType.AMOUNT_MISMATCH, open("또"))));
    }

    /** ID를 뺀 이슈 행. 만든 순서대로다. */
    private List<String> issueRows() {
        return jdbcTemplate.query("""
                SELECT source_ref, issue_type, status, detail, first_seen_at, last_seen_at, resolved_at,
                       resolution_ref
                FROM reconciliation_issue ORDER BY id""", (rs, rowNum) -> String.join("|",
                rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getString(6), String.valueOf(rs.getString(7)), String.valueOf(rs.getString(8))));
    }

    @Test
    void applyAllHandlesMixedUnits() {
        inRun(run -> {
            seed(run);
            testTime.advance(Duration.ofHours(1));
            mixedUnits().forEach(unit -> recorder.apply(IssueStage.AUTHORIZATION, unit.sourceRef(), unit.verdicts(),
                    DAY, run));
        });
        List<String> oneByOne = issueRows();
        jdbcTemplate.update("DELETE FROM reconciliation_issue");
        testTime.set(TestTime.BASE_TIME);

        inRun(run -> {
            seed(run);
            testTime.advance(Duration.ofHours(1));
            clearInvocations(hooks);
            recorder.applyAll(IssueStage.AUTHORIZATION, mixedUnits(), DAY, run);
            verify(hooks, times(1)).beforeIssueWrite(run.runId());
        });

        assertThat(issueRows()).containsExactlyElementsOf(oneByOne).hasSize(4);
        assertThat(issueOf(IssueType.AMOUNT_MISMATCH).detail()).isEqualTo("다시");
        assertThat(issueOf(IssueType.EXTERNAL_MISSING).status()).isEqualTo(IssueStatus.RESOLVED);
        assertThat(issueOf(IssueType.DUPLICATE_EXTERNAL).lastSeenAt()).isEqualTo(TestTime.BASE_TIME);
        assertThat(issues.findByStageAndSourceRefAndIssueType(IssueStage.AUTHORIZATION, OTHER_REF,
                IssueType.AMOUNT_MISMATCH).orElseThrow().detail()).isEqualTo("또");
    }

    @Test
    void applyAllRollsBackTogether() {
        List<IssueRecorder.IssueUnit> units = List.of(
                new IssueRecorder.IssueUnit(REF, Map.of(IssueType.AMOUNT_MISMATCH, open("앞"))),
                // 컬럼 길이를 넘겨 마지막 저장만 실패한다
                new IssueRecorder.IssueUnit("X".repeat(401), Map.of(IssueType.AMOUNT_MISMATCH, open("뒤"))));

        assertThatThrownBy(() -> inRun(run -> recorder.applyAll(IssueStage.AUTHORIZATION, units, DAY, run)))
                .hasStackTraceContaining("source_ref");

        assertThat(issues.count()).isZero();
    }

    @Test
    void lostRunWritesNothing() {
        TransactionTemplate separateTx = new TransactionTemplate(transactionManager);
        separateTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // 쓰기 직전에 다른 쪽이 이 실행을 중단 처리한다
        doAnswer(invocation -> {
            separateTx.executeWithoutResult(status -> runs.findForUpdateById(invocation.getArgument(0))
                    .orElseThrow().abandon(testTime.now()));
            return null;
        }).when(hooks).beforeIssueWrite(anyLong());

        assertThatThrownBy(() -> inRun(run -> apply(run, IssueType.AMOUNT_MISMATCH, open("차이"))))
                .isInstanceOf(RunLostException.class);

        assertThat(issues.count()).isZero();
    }

    @Test
    void raiseAcceptsOnlyWaitingOrOpen() {
        assertThatThrownBy(() -> raise(IssueStatus.RESOLVED, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> raise(null, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void closedIssueSurvivesClearAndSameAmountRaiseThroughRecorder() {
        inRun(run -> apply(run, IssueType.AMOUNT_MISMATCH, open("처음")));
        long id = issueOf(IssueType.AMOUNT_MISMATCH).id();
        Instant closedAt = testTime.now();
        long closureId = closeService.close(id, "확인함", null, "op").id();
        testTime.advance(Duration.ofHours(1));

        inRun(run -> {
            apply(run, IssueType.AMOUNT_MISMATCH, new Verdict.Clear("TX:1"));
            apply(run, IssueType.AMOUNT_MISMATCH, open("다시"));
        });

        ReconciliationIssue issue = issueOf(IssueType.AMOUNT_MISMATCH);
        assertThat(issue.status()).isEqualTo(IssueStatus.CLOSED);
        assertThat(issue.resolvedAt()).isEqualTo(closedAt);
        assertThat(issue.resolutionRef()).isEqualTo("CLOSURE:" + closureId);
        assertThat(issue.detail()).isEqualTo("처음");
        assertThat(issue.lastSeenAt()).isEqualTo(closedAt.plus(Duration.ofHours(1)));
    }

    @Test
    void closedIssueReopenedByRecorderKeepsItsClosureRow() {
        inRun(run -> apply(run, IssueType.AMOUNT_MISMATCH, open("처음")));
        long id = issueOf(IssueType.AMOUNT_MISMATCH).id();
        long closureId = closeService.close(id, "확인함", null, "op").id();

        inRun(run -> apply(run, IssueType.AMOUNT_MISMATCH,
                new Verdict.Raise(IssueStatus.OPEN, 10_000L, 7_000L, "금액이 또 달라짐", "A", 1L)));

        ReconciliationIssue issue = issueOf(IssueType.AMOUNT_MISMATCH);
        assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
        assertThat(issue.actualAmount()).isEqualTo(7_000L);
        assertThat(issue.resolvedAt()).isNull();
        assertThat(issue.resolutionRef()).isNull();
        assertThat(closures.findByIssueIdInOrderById(List.of(id))).singleElement().satisfies(closure -> {
            assertThat(closure.id()).isEqualTo(closureId);
            assertThat(closure.actualAmount()).isEqualTo(9_000L);
        });
    }
}
