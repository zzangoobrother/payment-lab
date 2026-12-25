package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.settlement.batch.CloseSettlementJob;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.SettlementItem;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.IssueClosureRepository;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemLineRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemRepository;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestRoutePolicies;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 조정 기록(4c 설계 5.8): 대상 확인, 재전송과 충돌, 이슈 종결의 근거. */
class AdjustmentServiceTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    AdjustmentService service;
    @Autowired
    IssueCloseService closeService;
    @Autowired
    CloseSettlementJob closeJob;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    SettlementAdjustmentRepository adjustments;
    @Autowired
    SettlementItemRepository items;
    @Autowired
    SettlementItemLineRepository lines;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    IssueClosureRepository closures;
    @MockitoSpyBean
    SettlementHooks hooks;

    private String groupA;
    private String groupB;

    /** A·B에 한 건씩 청구하고, A만 적재·대사·마감한다. B의 파일은 아직 받지 않았다. */
    @BeforeEach
    void closedGroupA() {
        paidPayment("O-A");
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        paidPayment("O-B");
        for (String provider : List.of("A", "B")) {
            submitJob.run(DAY, provider, "ops", "테스트");
        }
        testTime.advance(Duration.ofDays(1));
        importAll("A");
        reconcileJob.run(DAY, "ops", "테스트");
        closeJob.run(DAY, "closer", "일일 마감");
        groupA = groupId("A");
    }

    /** 지급 예정 파일을 먼저 받아야 그 뒤의 매입 결과 파일이 FINAL이다. */
    private void importAll(String provider) {
        var mock = "A".equals(provider) ? mockGateway : mockGatewayB;
        byte[] payouts = mock.settlementFile("payouts", DAY);
        importJob.upload(SourceType.TRANSACTIONS, provider, DAY, mock.settlementFile("transactions", DAY), "ops",
                "테스트");
        importJob.upload(SourceType.ACQUISITIONS, provider, DAY, mock.settlementFile("acquisitions", DAY), "ops",
                "테스트");
        importJob.upload(SourceType.PAYOUTS, provider, DAY, payouts, "ops", "테스트");
    }

    private String groupId(String provider) {
        return jdbcTemplate.queryForObject("SELECT DISTINCT payout_group_id FROM acquisition_record"
                + " WHERE provider = ?", String.class, provider);
    }

    private String acquisitionIdOfA() {
        return jdbcTemplate.queryForObject("SELECT external_acquisition_id FROM acquisition_record"
                + " WHERE provider = 'A'", String.class);
    }

    private AdjustmentService.Command command(String ref, String provider, String groupId,
            String externalAcquisitionId, long amount, String reason) {
        return new AdjustmentService.Command(ref, provider, groupId, externalAcquisitionId, amount, reason);
    }

    private AdjustmentService.Command groupCommand(long amount, String reason) {
        return command("ADJ-1", "A", groupA, null, amount, reason);
    }

    private SettlementItem closedItemA() {
        return items.findClosedGroupItem("A", groupA).orElseThrow();
    }

    @Test
    void recordsAdjustmentForClosedGroup() {
        testTime.advance(Duration.ofHours(1));

        AdjustmentService.Recorded recorded = service.record(groupCommand(-100, "입금 차이"), "op-kim");

        assertThat(recorded.created()).isTrue();
        assertThat(adjustments.findAll()).singleElement().satisfies(saved -> {
            assertThat(saved.id()).isEqualTo(recorded.adjustment().id());
            assertThat(saved.adjustmentRef()).isEqualTo("ADJ-1");
            assertThat(saved.targetItemId()).isEqualTo(closedItemA().id());
            assertThat(saved.targetLineId()).isNull();
            assertThat(saved.amount()).isEqualTo(-100);
            assertThat(saved.reason()).isEqualTo("입금 차이");
            assertThat(saved.createdBy()).isEqualTo("op-kim");
            assertThat(saved.createdAt()).isEqualTo(testTime.now());
        });
    }

    @Test
    void recordsAdjustmentForMemberLine() {
        String acquisitionId = acquisitionIdOfA();

        SettlementAdjustment saved = service.record(
                command("ADJ-1", "A", groupA, acquisitionId, 500, "원거래 정정"), "op").adjustment();

        assertThat(saved.targetItemId()).isEqualTo(closedItemA().id());
        assertThat(saved.targetLineId()).isEqualTo(lines
                .findByItemIdAndExternalAcquisitionId(closedItemA().id(), acquisitionId).orElseThrow().id());
    }

    @Test
    void replayWithSameContentReturnsExisting() {
        SettlementAdjustment first = service.record(groupCommand(-100, "입금 차이"), "op-kim").adjustment();
        testTime.advance(Duration.ofHours(1));

        // 실행자는 비교하지 않는다
        AdjustmentService.Recorded replay = service.record(groupCommand(-100, "입금 차이"), "op-lee");

        assertThat(replay.created()).isFalse();
        assertThat(replay.adjustment().id()).isEqualTo(first.id());
        assertThat(replay.adjustment().createdBy()).isEqualTo("op-kim");
        assertThat(replay.adjustment().createdAt()).isEqualTo(first.createdAt());
        assertThat(adjustments.count()).isEqualTo(1);
    }

    @Test
    void sameRefWithDifferentAmountReasonOrTargetConflicts() {
        service.record(groupCommand(-100, "입금 차이"), "op");
        // 대상 항목이 다른 경우를 만들려면 B도 마감해야 한다
        importAll("B");
        reconcileJob.run(DAY, "ops", "테스트");
        closeJob.run(DAY, "closer", "일일 마감");
        groupB = groupId("B");

        List<AdjustmentService.Command> changed = List.of(
                groupCommand(-101, "입금 차이"),
                groupCommand(-100, "다른 사유"),
                command("ADJ-1", "A", groupA, acquisitionIdOfA(), -100, "입금 차이"),
                command("ADJ-1", "B", groupB, null, -100, "입금 차이"));
        for (AdjustmentService.Command command : changed) {
            assertThatThrownBy(() -> service.record(command, "op")).as(command.toString())
                    .isInstanceOf(AdjustmentRefConflictException.class);
        }
        assertThat(adjustments.findAll()).singleElement()
                .satisfies(saved -> assertThat(saved.amount()).isEqualTo(-100));
    }

    @Test
    void unclosedGroupOrUnknownLineIsNotFound() {
        importAll("B");
        reconcileJob.run(DAY, "ops", "테스트");
        groupB = groupId("B");
        String acquisitionIdOfB = jdbcTemplate.queryForObject("SELECT external_acquisition_id"
                + " FROM acquisition_record WHERE provider = 'B'", String.class);
        // 마감되지 않은 그룹
        assertNotFound(command("ADJ-1", "B", groupB, null, -100, "사유"));
        // PREPARED 회차에만 있는 그룹
        doThrow(new IllegalStateException("중단")).doCallRealMethod()
                .when(hooks).afterCloseChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> closeJob.run(DAY, "closer", "일일 마감")).hasMessage("중단");
        assertThat(count("SELECT COUNT(*) FROM settlement_item WHERE provider = 'B'")).isEqualTo(1);
        assertNotFound(command("ADJ-1", "B", groupB, null, -100, "사유"));
        // 없는 원거래, 다른 그룹의 원거래, 결제사가 다른 그룹 ID
        assertNotFound(command("ADJ-1", "A", groupA, "NONE", -100, "사유"));
        assertNotFound(command("ADJ-1", "A", groupA, acquisitionIdOfB, -100, "사유"));
        assertNotFound(command("ADJ-1", "B", groupA, null, -100, "사유"));

        assertThat(adjustments.count()).isZero();
    }

    private void assertNotFound(AdjustmentService.Command command) {
        assertThatThrownBy(() -> service.record(command, "op")).as(command.toString())
                .isInstanceOf(SettlementItemNotFoundException.class);
    }

    @Test
    void closingIssueWithAdjustmentLinksIt() {
        SettlementAdjustment adjustment = service.record(groupCommand(-100, "입금 차이"), "op").adjustment();
        long issueId = issues.save(ReconciliationIssue.raise(IssueStage.AUTHORIZATION, "AUTH:A:R-1",
                IssueType.AMOUNT_MISMATCH,
                new Verdict.Raise(IssueStatus.OPEN, 10_000L, 9_900L, null, "A",
                        null), DAY, testTime.now())).id();

        closeService.close(issueId, "조정으로 처리", "ADJ-1", "op");

        assertThat(closures.findByIssueIdInOrderById(List.of(issueId))).singleElement()
                .satisfies(closure -> assertThat(closure.adjustmentId()).isEqualTo(adjustment.id()));
        assertThat(jdbcTemplate.queryForObject("SELECT adjustment_id FROM issue_closure WHERE issue_id = ?",
                Long.class, issueId)).isEqualTo(adjustment.id());
    }
}
