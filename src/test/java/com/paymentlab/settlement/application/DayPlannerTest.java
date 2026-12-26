package com.paymentlab.settlement.application;

import static com.paymentlab.settlement.domain.ChainStep.ACQUISITIONS;
import static com.paymentlab.settlement.domain.ChainStep.PAYOUTS;
import static com.paymentlab.settlement.domain.ChainStep.SUBMIT;
import static com.paymentlab.settlement.domain.ChainStep.TRANSACTIONS;
import static com.paymentlab.settlement.domain.StepState.BLOCKED;
import static com.paymentlab.settlement.domain.StepState.DONE;
import static com.paymentlab.settlement.domain.StepState.RUN;
import static com.paymentlab.settlement.domain.StepState.WAITING;
import static com.paymentlab.settlement.domain.StepState.WAIVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.settlement.application.ChainRules.StepView;
import com.paymentlab.settlement.batch.CloseSettlementJob;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.ChainStep;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.StepState;
import com.paymentlab.settlement.infrastructure.ChainFactsReader;
import com.paymentlab.settlement.infrastructure.ClosePreconditionReader.Unmet;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.SourceFileFixtures;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestGatewayFaults;
import com.paymentlab.support.TestRoutePolicies;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 일별 체인의 사실 읽기와 판정(4d 설계 5.3). 사실은 실제 작업 실행과 스파이로 만든다. */
class DayPlannerTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);
    private static final int TRANSACTION_AMOUNT_COLUMN = 4;
    private static final int PAYOUT_NET_COLUMN = 3;

    @Autowired
    DayPlanner planner;
    @Autowired
    ChainFactsReader facts;
    @Autowired
    SettlementProperties properties;
    @Autowired
    BusinessCalendar calendar;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    CloseSettlementJob closeJob;
    @Autowired
    CancelService cancelService;
    @MockitoSpyBean
    SettlementGateway settlementGateway;
    @MockitoSpyBean
    SourceFileParser parser;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    CloseEvaluator closeEvaluator;

    private StepView step(DayPlanner target, LocalDate date, String provider, ChainStep step) {
        return target.steps(date).get(provider).get(step.ordinal());
    }

    private StepView step(LocalDate date, ChainStep step) {
        return step(planner, date, "A", step);
    }

    private static StepView view(ChainStep step, StepState state, String cause) {
        return new StepView(step, state, cause);
    }

    private void submit(LocalDate date, String provider) {
        submitJob.run(date, provider, "ops", "테스트");
    }

    private void download(JobType type, LocalDate date, String provider) {
        importJob.run(type, date, provider, "ops", "테스트");
    }

    private void upload(SourceType type, LocalDate date, byte[] content) {
        importJob.upload(type, "A", date, content, "ops", "테스트");
    }

    private String purchaseRequestId(long paymentId) {
        return "ACQ-" + count("""
                SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ? AND e.action = 'AUTHORIZE'""", paymentId);
    }

    private void loseAcquisitionResponseOf(long paymentId) {
        String requestId = purchaseRequestId(paymentId);
        TestGatewayFaults.losesResponseAfterAccepting(settlementGateway,
                submission -> submission.requestId().equals(requestId));
    }

    private String requestStatus(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM acquisition_request WHERE request_id = ?",
                String.class, purchaseRequestId(paymentId));
    }

    /** 첫 데이터 행의 한 금액에 100원을 더해 바이트가 다른 올바른 파일을 만든다. */
    private static byte[] inflate(byte[] file, int column) {
        AtomicBoolean first = new AtomicBoolean(true);
        return CsvTamper.of(file)
                .replace(row -> first.getAndSet(false), row -> {
                    List<String> copy = new ArrayList<>(row);
                    copy.set(column, Long.toString(Long.parseLong(copy.get(column)) + 100));
                    return copy;
                })
                .build();
    }

    private long fileId(SourceType type, LocalDate date) {
        return count("SELECT id FROM import_file WHERE source_type = ? AND source = 'A' AND business_date = ?",
                type.name(), date);
    }

    /** 첫 청크를 커밋한 뒤 중단해 LOADING 파일을 남긴다. */
    private void interruptedUpload(SourceType type, LocalDate date, byte[] content) {
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> upload(type, date, content)).hasMessage("중단");
        reset(hooks);
    }

    private DayPlanner plannerWaiting(Duration submitWait, LocalDate startDate) {
        SettlementProperties.Schedule base = properties.schedule();
        return planner.withSchedule(new SettlementProperties.Schedule(base.enabled(), startDate, base.pollInterval(),
                base.startDelay(), submitWait, base.lookbackDays(), base.retryMin(), base.retryMax(), base.lease()));
    }

    @Test
    void submitFactsLookOnlyAtLedgerEntriesOfThatDay() {
        long earlier = paidPayment("O-1");
        loseAcquisitionResponseOf(earlier);
        submit(DAY, "A");
        // 영업일 경계의 원장은 뒤 영업일의 것이다
        testTime.set(calendar.endOf(DAY));
        paidPayment("O-2");
        assertThat(facts.ledgerConfirmed("A", calendar.startOf(DAY), calendar.endOf(DAY))).isFalse();
        testTime.advance(Duration.ofDays(1));

        submit(NEXT_DAY, "A");

        assertThat(requestStatus(earlier)).isEqualTo("UNKNOWN");
        assertThat(step(NEXT_DAY, SUBMIT)).isEqualTo(view(SUBMIT, DONE, null));
        assertThat(facts.ledgerConfirmed("A", calendar.startOf(DAY), calendar.endOf(DAY))).isFalse();
        assertThat(facts.ledgerConfirmed("A", calendar.startOf(NEXT_DAY), calendar.endOf(NEXT_DAY))).isTrue();
        // 결제사 이름은 바이트가 같아야 한다
        assertThat(facts.ledgerConfirmed("a", calendar.startOf(DAY), calendar.endOf(DAY))).isTrue();
        assertThat(facts.submitSucceeded("a", DAY)).isFalse();
    }

    @Test
    void deferredCancelEntryKeepsSubmitUnfinished() {
        long paymentId = paidPayment("O-1");
        loseAcquisitionResponseOf(paymentId);
        submit(DAY, "A");
        assertThat(step(DAY, SUBMIT)).isEqualTo(view(SUBMIT, RUN, null));
        testTime.set(calendar.endOf(DAY));
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-1", paymentId));
        testTime.advance(Duration.ofHours(1));
        // 승인 청구가 UNKNOWN이라 취소 원장의 청구를 만들지 않았다
        submit(NEXT_DAY, "A");
        assertThat(count("SELECT COUNT(*) FROM acquisition_request")).isEqualTo(1);
        assertThat(step(NEXT_DAY, SUBMIT)).isEqualTo(view(SUBMIT, RUN, null));

        TestGatewayFaults.heal(settlementGateway);
        // 승인 청구를 확정한 실행은 취소 청구를 만들기 전에 만들기 단계를 지났다
        submit(NEXT_DAY, "A");
        assertThat(requestStatus(paymentId)).isEqualTo("ACCEPTED");
        assertThat(step(NEXT_DAY, SUBMIT)).isEqualTo(view(SUBMIT, RUN, null));

        submit(NEXT_DAY, "A");
        assertThat(count("SELECT COUNT(*) FROM acquisition_request WHERE status = 'ACCEPTED'")).isEqualTo(2);
        assertThat(step(NEXT_DAY, SUBMIT)).isEqualTo(view(SUBMIT, DONE, null));
    }

    @Test
    void dayWithoutLedgerStillNeedsOneSucceededSubmit() {
        testTime.advance(Duration.ofDays(1));
        assertThat(step(DAY, SUBMIT)).isEqualTo(view(SUBMIT, RUN, null));

        submit(DAY, "A");

        assertThat(step(DAY, SUBMIT)).isEqualTo(view(SUBMIT, DONE, null));
        assertThat(step(planner, DAY, "B", SUBMIT)).isEqualTo(view(SUBMIT, RUN, null));
        assertThat(step(NEXT_DAY, SUBMIT)).isEqualTo(view(SUBMIT, RUN, null));
        // 실패한 실행은 세지 않는다
        jdbcTemplate.update("UPDATE settlement_job_run SET status = 'FAILED'");
        assertThat(step(DAY, SUBMIT)).isEqualTo(view(SUBMIT, RUN, null));
    }

    @Test
    void uploadedPayoutIsLoadedButNotClosed() {
        testTime.advance(Duration.ofDays(1));
        submit(DAY, "A");
        upload(SourceType.PAYOUTS, DAY, mockGateway.settlementFile("payouts", DAY));

        assertThat(facts.fileFacts(SourceType.PAYOUTS, "A", DAY).loaded()).isTrue();
        assertThat(facts.closed("A", DAY)).isFalse();
        assertThat(step(DAY, PAYOUTS)).isEqualTo(view(PAYOUTS, RUN, null));
        assertThat(step(DAY, ACQUISITIONS)).isEqualTo(view(ACQUISITIONS, WAITING, "PAYOUTS_PENDING"));

        download(JobType.IMPORT_PAYOUTS, DAY, "A");

        assertThat(facts.closed("A", DAY)).isTrue();
        assertThat(facts.closed("B", DAY)).isFalse();
        assertThat(step(DAY, PAYOUTS)).isEqualTo(view(PAYOUTS, DONE, null));
        assertThat(step(DAY, ACQUISITIONS)).isEqualTo(view(ACQUISITIONS, RUN, null));
    }

    @Test
    void downloadedRejectedPayoutCountsAsClosedAndBlocks() {
        paidPayment("O-1");
        submit(DAY, "A");
        testTime.advance(Duration.ofDays(1));
        SourceFileFixtures.rejectWhen(parser, SourceType.PAYOUTS, "A", DAY, RejectReason.MERCHANT_MISMATCH);
        assertThatThrownBy(() -> download(JobType.IMPORT_PAYOUTS, DAY, "A"))
                .isInstanceOf(SourceFileRejectedException.class);

        assertThat(facts.closed("A", DAY)).isTrue();
        assertThat(step(DAY, PAYOUTS)).isEqualTo(view(PAYOUTS, BLOCKED, "REJECTED_FILE"));
        assertThat(step(DAY, ACQUISITIONS)).isEqualTo(view(ACQUISITIONS, WAITING, "PAYOUTS_PENDING"));

        SourceFileFixtures.acceptAgain(parser);
        upload(SourceType.PAYOUTS, DAY, inflate(mockGateway.settlementFile("payouts", DAY), PAYOUT_NET_COLUMN));

        assertThat(step(DAY, PAYOUTS)).isEqualTo(view(PAYOUTS, DONE, null));
    }

    @Test
    void laterDayDownloadClosesEarlierDay() {
        testTime.advance(Duration.ofDays(3));
        LocalDate later = DAY.plusDays(2);
        assertThat(step(plannerWaiting(Duration.ofDays(7), null), DAY, "A", PAYOUTS))
                .isEqualTo(view(PAYOUTS, WAITING, "SUBMIT_PENDING"));

        // DAY+1과 DAY+2만 받는다. DAY의 파일은 없다
        download(JobType.IMPORT_PAYOUTS, later, "A");

        assertThat(facts.closed("A", DAY)).isTrue();
        assertThat(facts.closed("A", later)).isTrue();
        assertThat(facts.closed("A", later.plusDays(1))).isFalse();
        // 이미 닫힌 날은 ①이 남아 있어도 내려받는다
        assertThat(step(plannerWaiting(Duration.ofDays(7), null), DAY, "A", SUBMIT).state()).isEqualTo(RUN);
        assertThat(step(plannerWaiting(Duration.ofDays(7), null), DAY, "A", PAYOUTS))
                .isEqualTo(view(PAYOUTS, RUN, null));
    }

    @Test
    void uploadedRejectedFileDoesNotBlock() {
        testTime.advance(Duration.ofDays(1));
        assertThatThrownBy(() -> upload(SourceType.TRANSACTIONS, DAY, new byte[] {'x'}))
                .isInstanceOf(SourceFileRejectedException.class);

        assertThat(count("SELECT COUNT(*) FROM import_file WHERE status = 'REJECTED'")).isEqualTo(1);
        assertThat(step(DAY, TRANSACTIONS)).isEqualTo(view(TRANSACTIONS, RUN, null));
    }

    @Test
    void stuckLoadingBlocksEveryDayOfThatSourceUntilRevalidated() {
        paidPayment("O-1");
        testTime.advance(Duration.ofDays(1));
        // 결제사의 파일과 바이트가 달라야 내려받은 시각이 남지 않는다
        byte[] stuck = inflate(mockGateway.settlementFile("transactions", DAY), TRANSACTION_AMOUNT_COLUMN);
        interruptedUpload(SourceType.TRANSACTIONS, DAY, stuck);
        long stuckId = fileId(SourceType.TRANSACTIONS, DAY);
        SourceFileFixtures.rejectContent(parser, stuck, RejectReason.MALFORMED_ROW);
        assertThatThrownBy(() -> download(JobType.IMPORT_TRANSACTIONS, DAY, "A"))
                .isInstanceOf(SourceFileRejectedException.class);

        StepView blocked = view(TRANSACTIONS, BLOCKED, "STUCK_LOADING_FILE");
        assertThat(step(DAY, TRANSACTIONS)).isEqualTo(blocked);
        assertThat(step(NEXT_DAY, TRANSACTIONS)).isEqualTo(blocked);
        assertThat(step(planner, DAY, "B", TRANSACTIONS).state()).isEqualTo(RUN);
        assertThat(step(DAY, PAYOUTS).state()).isNotEqualTo(BLOCKED);

        assertThatThrownBy(() -> importJob.revalidate(stuckId, "ops", "재검증"))
                .isInstanceOf(SourceFileRejectedException.class);

        assertThat(step(DAY, TRANSACTIONS)).isEqualTo(view(TRANSACTIONS, RUN, null));
        assertThat(step(NEXT_DAY, TRANSACTIONS)).isEqualTo(view(TRANSACTIONS, RUN, null));
    }

    @Test
    void interruptedLoadingWithoutReasonDoesNotBlock() {
        paidPayment("O-1");
        testTime.advance(Duration.ofDays(1));
        interruptedUpload(SourceType.TRANSACTIONS, DAY, mockGateway.settlementFile("transactions", DAY));

        assertThat(count("SELECT COUNT(*) FROM import_file WHERE status = 'LOADING'")).isEqualTo(1);
        assertThat(step(DAY, TRANSACTIONS)).isEqualTo(view(TRANSACTIONS, RUN, null));
    }

    @Test
    void earlierDayAwaitingSubmitHoldsLaterPayouts() {
        testTime.advance(Duration.ofDays(2));
        DayPlanner waiting = plannerWaiting(Duration.ofHours(48), null);
        submit(NEXT_DAY, "A");
        StepView held = view(PAYOUTS, WAITING, "EARLIER_DAY_SUBMIT_PENDING");

        assertThat(step(waiting, NEXT_DAY, "A", SUBMIT).state()).isEqualTo(DONE);
        assertThat(step(waiting, NEXT_DAY, "A", PAYOUTS)).isEqualTo(held);
        // 다른 결제사는 자기 ①을 기다린다
        assertThat(step(waiting, NEXT_DAY, "B", PAYOUTS)).isEqualTo(view(PAYOUTS, WAITING, "SUBMIT_PENDING"));
        // 기한이 지난 앞선 영업일은 막지 않는다
        assertThat(step(NEXT_DAY, PAYOUTS)).isEqualTo(view(PAYOUTS, RUN, null));
        // start-date보다 앞선 영업일은 보지 않는다
        assertThat(step(plannerWaiting(Duration.ofHours(48), NEXT_DAY), NEXT_DAY, "A", PAYOUTS))
                .isEqualTo(view(PAYOUTS, RUN, null));

        // 업로드는 D를 닫았다는 근거가 아니다
        upload(SourceType.PAYOUTS, DAY, mockGateway.settlementFile("payouts", DAY));
        assertThat(step(waiting, NEXT_DAY, "A", PAYOUTS)).isEqualTo(held);

        download(JobType.IMPORT_PAYOUTS, DAY, "A");

        assertThat(step(waiting, DAY, "A", SUBMIT).state()).isEqualTo(RUN);
        assertThat(step(waiting, NEXT_DAY, "A", PAYOUTS)).isEqualTo(view(PAYOUTS, RUN, null));
    }

    @Test
    void finishedSubmitOfEarlierDayReleasesLaterPayouts() {
        testTime.advance(Duration.ofDays(2));
        DayPlanner waiting = plannerWaiting(Duration.ofHours(48), null);
        submit(NEXT_DAY, "A");
        assertThat(step(waiting, NEXT_DAY, "A", PAYOUTS).state()).isEqualTo(WAITING);

        submit(DAY, "A");

        assertThat(step(waiting, NEXT_DAY, "A", PAYOUTS)).isEqualTo(view(PAYOUTS, RUN, null));
    }

    @Test
    void submitDeadlineIsExclusiveAtTheExactInstant() {
        Instant deadline = calendar.endOf(DAY).plus(Duration.ofHours(24));
        testTime.set(deadline.minus(1, ChronoUnit.MICROS));

        DayPlan before = planner.plan(DAY);
        assertThat(before.submitDeadline()).isEqualTo(deadline);
        assertThat(before.submitDeadlinePassed()).isFalse();
        assertThat(step(DAY, SUBMIT)).isEqualTo(view(SUBMIT, RUN, null));

        testTime.set(deadline);

        assertThat(planner.plan(DAY).submitDeadlinePassed()).isTrue();
        assertThat(step(DAY, SUBMIT)).isEqualTo(view(SUBMIT, WAIVED, "SUBMIT_DEADLINE_PASSED"));
    }

    /** A와 B에 한 건씩 결제해 청구하고, D+1에 두 결제사의 세 파일을 적재한다. 대사는 하지 않는다. */
    private void paidSubmittedAndImported() {
        paidPayment("O-A");
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        paidPayment("O-B");
        submit(DAY, "A");
        submit(DAY, "B");
        testTime.advance(Duration.ofDays(1));
        for (String provider : List.of("A", "B")) {
            download(JobType.IMPORT_TRANSACTIONS, DAY, provider);
            download(JobType.IMPORT_PAYOUTS, DAY, provider);
            download(JobType.IMPORT_ACQUISITIONS, DAY, provider);
        }
    }

    private void reconcile() {
        reconcileJob.run(DAY, "ops", "테스트");
    }

    @Test
    void planReadsUnmetAndCandidateCounts() {
        paidSubmittedAndImported();

        DayPlan before = planner.plan(DAY);
        assertThat(before.businessDate()).isEqualTo(DAY);
        assertThat(before.providers()).containsOnlyKeys("A", "B").isEqualTo(planner.steps(DAY));
        assertThat(before.stepsFinished()).isTrue();
        assertThat(before.unmet()).contains(Unmet.NO_RECONCILE_OF_DATE);
        assertThat(before.reconcileNeeded()).isTrue();
        assertThat(before.closeNeeded()).isFalse();
        assertThat(before.done()).isFalse();

        reconcile();

        DayPlan reconciled = planner.plan(DAY);
        assertThat(reconciled.unmet()).isEmpty();
        assertThat(reconciled.reconcileNeeded()).isFalse();
        assertThat(reconciled.prepared()).isNull();
        assertThat(reconciled.candidates()).isEqualTo(2);
        assertThat(reconciled.included()).isEqualTo(2);
        assertThat(reconciled.pendingAdjustments()).isZero();
        assertThat(reconciled.closeNeeded()).isTrue();
        assertThat(reconciled.done()).isFalse();

        closeJob.run(DAY, "ops", "마감");

        DayPlan closed = planner.plan(DAY);
        assertThat(closed.candidates()).isZero();
        assertThat(closed.closeNeeded()).isFalse();
        assertThat(closed.done()).isTrue();
    }

    @Test
    void planOfInstanceMadeByWithScheduleReadsOneSnapshot() throws Exception {
        paidSubmittedAndImported();
        reconcile();
        DayPlanner copy = planner.withSchedule(properties.schedule());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.getAndSet(false)) {
                entered.countDown();
                assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            }
            return invocation.callRealMethod();
        }).when(closeEvaluator).evaluate(DAY);
        doThrow(new IllegalStateException("확정 전 중단")).when(hooks).afterCloseChunkCommitted(anyLong(), eq(0));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DayPlan> planning = executor.submit(() -> copy.plan(DAY));
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> closeJob.run(DAY, "ops", "마감")).hasMessage("확정 전 중단");
            release.countDown();

            DayPlan old = planning.get(30, TimeUnit.SECONDS);
            assertThat(old.prepared()).isNull();
            assertThat(old.candidates()).isEqualTo(2);
            assertThat(old.included()).isEqualTo(2);
            assertThat(copy.plan(DAY).prepared()).isNotNull();
        } finally {
            release.countDown();
            executor.shutdownNow();
            reset(hooks);
        }
    }

    @Test
    void preparedRunMakesPlanNeitherCloseNeededNorDone() {
        paidSubmittedAndImported();
        reconcile();
        // 항목을 모두 커밋하고 확정 직전에 중단한다. 청크 하나가 그룹 하나라 둘째 청크 뒤다
        doThrow(new IllegalStateException("확정 전 중단")).when(hooks).afterCloseChunkCommitted(anyLong(), eq(1));
        assertThatThrownBy(() -> closeJob.run(DAY, "ops", "마감")).hasMessage("확정 전 중단");
        reset(hooks);
        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isEqualTo(2);

        DayPlan plan = planner.plan(DAY);

        long runId = count("SELECT id FROM settlement_run WHERE status = 'PREPARED'");
        assertThat(plan.prepared()).isEqualTo(new DayPlan.PreparedRun(runId, DAY));
        assertThat(plan.stepsFinished()).isTrue();
        assertThat(plan.unmet()).isEmpty();
        assertThat(plan.candidates()).isZero();
        assertThat(plan.included()).isZero();
        assertThat(plan.pendingAdjustments()).isZero();
        assertThat(plan.closeNeeded()).isFalse();
        assertThat(plan.done()).isFalse();
        // 다른 영업일의 판정도 미완료 회차를 본다
        assertThat(planner.plan(DAY.minusDays(1)).prepared()).isEqualTo(plan.prepared());
    }
}
