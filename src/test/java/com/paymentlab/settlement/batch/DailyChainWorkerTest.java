package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.ops.metrics.SettlementSnapshot;
import com.paymentlab.ops.metrics.SnapshotJdbc;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.settlement.application.AdjustmentService;
import com.paymentlab.settlement.application.CloseEvaluation;
import com.paymentlab.settlement.application.CloseEvaluator;
import com.paymentlab.settlement.application.IssueCloseService;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.RejectReason;
import com.paymentlab.settlement.application.RunLostException;
import com.paymentlab.settlement.application.SettlementCloseAborter;
import com.paymentlab.settlement.application.SettlementCloseInProgressException;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.application.SourceFileParser;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.ExclusionReason;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.PayoutRef;
import com.paymentlab.settlement.domain.ScheduleDay;
import com.paymentlab.settlement.domain.ScheduleDayStatus;
import com.paymentlab.settlement.domain.SettlementRun;
import com.paymentlab.settlement.domain.SettlementRunStatus;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.domain.TargetDisposition;
import com.paymentlab.settlement.infrastructure.ScheduleDayRepository;
import com.paymentlab.settlement.infrastructure.ScheduleStateRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.ExpectedSnapshot;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.PartialCancelScenarios;
import com.paymentlab.support.PrematurePayoutWatch;
import com.paymentlab.support.SourceFileFixtures;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestGatewayFaults;
import com.paymentlab.support.TestRoutePolicies;
import com.paymentlab.support.TestTime;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 일별 체인의 주기(4d 설계 5.3, 5.4, 6장 CH). 주기 한 번을 직접 부르고 시각은 TestTime으로 옮긴다. */
@TestPropertySource(properties = {"settlement.schedule.start-date=2026-12-16", "settlement.close.chunk-size=1"})
class DailyChainWorkerTest extends PartialCancelScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);
    private static final LocalDate THIRD_DAY = DAY.plusDays(2);
    private static final List<String> PROVIDERS = List.of("A", "B");
    private static final int PAYOUT_MERCHANT_COLUMN = 1;
    private static final int PAYOUT_NET_COLUMN = 3;
    private static final int TRANSACTION_AMOUNT_COLUMN = 4;

    @Autowired
    DailyChainWorker worker;
    @MockitoSpyBean
    CloseSettlementJob closeJob;
    @Autowired
    ReconcileJob reconcileJob;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    SettlementCloseAborter aborter;
    @Autowired
    IssueCloseService issueCloseService;
    @Autowired
    AdjustmentService adjustmentService;
    @Autowired
    CancelService cancelService;
    @Autowired
    CloseEvaluator closeEvaluator;
    @Autowired
    ScheduleDayRepository days;
    @Autowired
    ScheduleStateRepository scheduleState;
    @Autowired
    SettlementRunRepository runs;
    @Autowired
    SettlementProperties properties;
    @Autowired
    BusinessCalendar calendar;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    SettlementGateway settlementGateway;
    @MockitoSpyBean
    SourceFileParser parser;
    @Autowired
    DataSource dataSource;

    private PrematurePayoutWatch watch;
    /** 결제를 마친 뒤의 결제·포인트 행. 체인은 이를 바꾸지 않는다. */
    private LedgerSnapshot ledger;
    private long firstPaymentOfA;

    @BeforeEach
    void watchPayoutDownloads() {
        watch = watchWaiting(properties.schedule().submitWait());
        onStep((date, scope, type) -> { });
        ledger = null;
    }

    @AfterEach
    void commonChecks() {
        ExpectedSnapshot.assertStoredHashesMatch(jdbcTemplate);
        assertThat(ledger).as("마지막 결제 뒤의 스냅샷(takeLedger)").isNotNull();
        assertLedgerUnchanged();
        watch.assertNoViolation();
        routePolicies.restoreSeed();
    }

    /** 마지막 결제 뒤에 부른다. 부르지 않은 테스트는 공통 검사에서 실패한다. */
    private void takeLedger() {
        ledger = LedgerSnapshot.take(jdbcTemplate);
    }

    private void assertLedgerUnchanged() {
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(ledger);
    }

    // ---- 훅 ----

    private interface Step {
        void accept(LocalDate businessDate, String scope, JobType type) throws Exception;
    }

    private PrematurePayoutWatch watchWaiting(Duration submitWait) {
        return new PrematurePayoutWatch(jdbcTemplate, calendar, testTime.clock(), DAY, submitWait);
    }

    /** 공통 검사를 먼저 하고 그 뒤에 action을 부른다. */
    private void onStep(Step action) {
        doAnswer(invocation -> {
            LocalDate date = invocation.getArgument(0);
            String scope = invocation.getArgument(1);
            JobType type = invocation.getArgument(2);
            watch.observe(date, scope, type);
            action.accept(date, scope, type);
            return null;
        }).when(hooks).beforeChainStep(any(), any(), any());
    }

    /** 걸어 둔 훅을 모두 풀고 공통 검사만 남긴다. */
    private void healHooks() {
        reset(hooks);
        onStep((date, scope, type) -> { });
    }

    /** 처음 호출된 스레드를 latch가 풀릴 때까지 붙잡는다. */
    private static final class Hold {

        private final CountDownLatch held = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean first = new AtomicBoolean(true);

        void pause() throws InterruptedException {
            if (first.compareAndSet(true, false)) {
                held.countDown();
                assertThat(release.await(60, TimeUnit.SECONDS)).isTrue();
            }
        }

        void awaitHeld() throws InterruptedException {
            assertThat(held.await(20, TimeUnit.SECONDS)).isTrue();
        }

        void release() {
            release.countDown();
        }
    }

    private static <T> T result(Future<T> future) throws Exception {
        return future.get(60, TimeUnit.SECONDS);
    }

    // ---- 준비 ----

    private DailyChainWorker.TickResult tick() {
        return worker.runOnce("test-owner");
    }

    private long pay(String orderRef, long amount) {
        testOrders.create(orderRef, Channel.ONLINE, amount);
        return paymentService.pay(command("PAY-" + orderRef, orderRef, amount, "mock-approve")).view().paymentId();
    }

    private void payA(String suffix) {
        pay("O-A" + suffix, 100_000);
    }

    private void payB(String suffix) {
        routePolicies.activate("test-b-only" + suffix, List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        paidPayment("O-B" + suffix);
        routePolicies.restoreSeed();
    }

    /** S-3의 결제: A는 PDF 예시(100,000 + 110,000, 취소 30,000), B는 80,000원 한 건. */
    private void paid() {
        firstPaymentOfA = pay("O-1", 100_000);
        pay("O-2", 110_000);
        long canceled = pay("O-3", 30_000);
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-" + canceled, canceled));
        payB("");
    }

    /** S-3의 결제만 하고 D+1 10:00(영업 시간대)으로 옮긴다. 작업은 실행하지 않는다. */
    private void paidDay() {
        paid();
        nextDay();
        takeLedger();
    }

    private void nextDay() {
        testTime.advance(Duration.ofDays(1));
    }

    private void submit(LocalDate date) {
        PROVIDERS.forEach(provider -> submitJob.run(date, provider, "ops", "테스트"));
    }

    private void download(LocalDate date) {
        for (String provider : PROVIDERS) {
            for (JobType type : List.of(JobType.IMPORT_TRANSACTIONS, JobType.IMPORT_PAYOUTS,
                    JobType.IMPORT_ACQUISITIONS)) {
                importJob.run(type, date, provider, "ops", "테스트");
            }
        }
    }

    private void reconcile(LocalDate date) {
        reconcileJob.run(date, "ops", "테스트");
    }

    /** 사람이 ①~⑤를 끝낸다. */
    private void settle(LocalDate date) {
        submit(date);
        download(date);
        reconcile(date);
    }

    private void manualClose(LocalDate date) {
        closeJob.run(date, "closer", "수동 마감");
    }

    /** 사람이 실행한 마감이 첫 청크 뒤 중단돼 PREPARED가 남는다. */
    private long interruptedClose(LocalDate date) {
        doThrow(new IllegalStateException("중단")).doCallRealMethod()
                .when(hooks).afterCloseChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> manualClose(date)).hasMessage("중단");
        return runs.findPrepared().orElseThrow().id();
    }

    private void failEveryCloseChunk() {
        doThrow(new IllegalStateException("이어 가기 실패")).when(hooks).beforeCloseChunkCommit(anyLong(), anyInt());
    }

    private void unreachable(String provider) {
        TestGatewayFaults.neverReaches(settlementGateway, submission -> submission.provider().equals(provider));
    }

    /** 그 결제사의 그 영업일 지급 예정 내려받기를 고쳐 돌려준다. */
    private void tamperPayouts(String provider, LocalDate date, int column, UnaryOperator<String> to) {
        doAnswer(invocation -> {
            SettlementFileResult.Downloaded downloaded = (SettlementFileResult.Downloaded) invocation.callRealMethod();
            return new SettlementFileResult.Downloaded(CsvTamper.of(downloaded.content())
                    .replace(row -> true, row -> {
                        List<String> copy = new ArrayList<>(row);
                        copy.set(column, to.apply(copy.get(column)));
                        return copy;
                    })
                    .build());
        }).when(settlementGateway).download(eq(provider), eq("payouts"), eq(date), anyLong());
    }

    /** B의 지급 순액을 100원 늘려 PAYOUT_GROSS_MISMATCH를 만든다. */
    private void inflatePayoutOfB(LocalDate date) {
        tamperPayouts("B", date, PAYOUT_NET_COLUMN, value -> Long.toString(Long.parseLong(value) + 100));
    }

    private void closeOpenIssues() {
        jdbcTemplate.queryForList("SELECT id FROM reconciliation_issue WHERE status = 'OPEN'", Long.class)
                .forEach(id -> issueCloseService.close(id, "결제사 확인", null, "op"));
    }

    private DailyChainWorker withSchedule(LocalDate startDate, Duration submitWait, int lookbackDays) {
        SettlementProperties.Schedule base = properties.schedule();
        return worker.withSchedule(new SettlementProperties.Schedule(base.enabled(), startDate, base.pollInterval(),
                base.startDelay(), submitWait, lookbackDays, base.retryMin(), base.retryMax(), base.lease()));
    }

    private void expireScheduleLease() {
        jdbcTemplate.update("UPDATE settlement_schedule_state SET lease_until = ? WHERE id = 1",
                LocalDateTime.ofInstant(testTime.now().minusSeconds(1), ZoneOffset.UTC));
    }

    // ---- 조회 ----

    private ScheduleDay day(LocalDate date) {
        return days.findById(date).orElseThrow();
    }

    private Map<String, Object> scheduleStateRow() {
        return jdbcTemplate.queryForMap("SELECT * FROM settlement_schedule_state WHERE id = 1");
    }

    private long jobRuns() {
        return count("SELECT COUNT(*) FROM settlement_job_run");
    }

    /** 스케줄이 그 영업일로 실행한 작업. "종류 scope" 형식이며 실행 순이다. */
    private List<String> scheduled(LocalDate date) {
        return jdbcTemplate.queryForList("SELECT CONCAT(job_type, ' ', scope) FROM settlement_job_run"
                + " WHERE triggered_by = 'system:scheduler' AND business_date = ? ORDER BY id", String.class, date);
    }

    private long scheduledCount(LocalDate date, JobType type, String scope) {
        return scheduled(date).stream().filter((type.name() + " " + scope)::equals).count();
    }

    private long closeRuns() {
        return count("SELECT COUNT(*) FROM settlement_job_run WHERE job_type = 'CLOSE_SETTLEMENT'");
    }

    private SettlementRun run(LocalDate date, int revision) {
        return runs.findAll().stream()
                .filter(run -> run.businessDate().equals(date) && run.revision() == revision)
                .findFirst().orElseThrow();
    }

    private List<String> itemProviders(long runId) {
        return jdbcTemplate.queryForList(
                "SELECT provider FROM settlement_item WHERE run_id = ? ORDER BY provider", String.class, runId);
    }

    private List<Map<String, Object>> storedRows(long runId) {
        List<Map<String, Object>> rows = new ArrayList<>(jdbcTemplate.queryForList(
                "SELECT * FROM settlement_item WHERE run_id = ? ORDER BY id", runId));
        rows.addAll(jdbcTemplate.queryForList("SELECT l.* FROM settlement_item_line l"
                + " JOIN settlement_item i ON i.id = l.item_id WHERE i.run_id = ? ORDER BY l.id", runId));
        rows.addAll(jdbcTemplate.queryForList("SELECT * FROM settlement_run WHERE id = ?", runId));
        return rows;
    }

    private String groupId(String provider) {
        return jdbcTemplate.queryForObject("SELECT DISTINCT payout_group_id FROM acquisition_record"
                + " WHERE provider = ? AND business_date = ?", String.class, provider, DAY);
    }

    private void addLines(ExpectedSnapshot expected, String provider) {
        jdbcTemplate.query("SELECT external_acquisition_id, request_id, amount FROM acquisition_record"
                + " WHERE provider = ? AND business_date = ?", rs -> {
                    expected.line(rs.getString("external_acquisition_id"), rs.getString("request_id"), "PURCHASE",
                            rs.getLong("amount"), rs.getLong("amount"), true, null);
                }, provider, DAY);
    }

    /** S-3의 기대 해시: A·B 두 그룹의 1회차. */
    private String expectedHash() {
        ExpectedSnapshot expected = ExpectedSnapshot.of(DAY, 1, "1");
        expected.group("A", groupId("A"), DAY.plusDays(2), "SCHEDULED", 210_000, 0, 210_000, "0.015", 3_150,
                206_850, 3_150, 210_000, 206_850, 0);
        addLines(expected, "A");
        expected.group("B", groupId("B"), DAY.plusDays(2), "SCHEDULED", AMOUNT, 0, AMOUNT, "0.015", 1_200, 78_800,
                1_200, AMOUNT, 78_800, 0);
        addLines(expected, "B");
        return expected.hash();
    }

    private String requestIdOf(String orderRef) {
        return "ACQ-" + count("""
                SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                JOIN payment p ON p.id = l.payment_id
                WHERE p.order_ref = ? AND e.action = 'AUTHORIZE'""", orderRef);
    }

    private String requestStatus(String requestId) {
        return jdbcTemplate.queryForObject("SELECT status FROM acquisition_request WHERE request_id = ?",
                String.class, requestId);
    }

    private long openIssues(String type) {
        return count("SELECT COUNT(*) FROM reconciliation_issue WHERE status = 'OPEN' AND issue_type = ?", type);
    }

    private static List<String> providerSteps(String provider) {
        return List.of("SUBMIT_ACQUISITION " + provider, "IMPORT_TRANSACTIONS " + provider,
                "IMPORT_PAYOUTS " + provider, "IMPORT_ACQUISITIONS " + provider);
    }

    private static List<String> wholeDay() {
        List<String> expected = new ArrayList<>(providerSteps("A"));
        expected.addAll(providerSteps("B"));
        expected.add("RECONCILE *");
        expected.add("CLOSE_SETTLEMENT *");
        return expected;
    }

    private void assertClosedDay(LocalDate date) {
        assertThat(day(date).status()).isEqualTo(ScheduleDayStatus.DONE);
        assertThat(run(date, 1).status()).isEqualTo(SettlementRunStatus.CLOSED);
    }

    // ---- 부분 취소(6b 설계 C-15c) ----

    /** 영업일 D에 카드 65,000원 결제에서 26,000원을 취소하고 다른 결제 100,000원을 더한 뒤 D+1로 옮긴다. */
    private long partiallyCanceledDay() {
        long example = paidExample("O-E");
        pay("O-M", 100_000);
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER, "C-B-" + example, example, List.of("B")));
        nextDay();
        return example;
    }

    /** 결제의 카드 원장에 만든 청구. "종류:금액:상태:청구 영업일"이고 만든 순서다. */
    private List<String> requestRows(long paymentId) {
        return jdbcTemplate.queryForList("""
                SELECT CONCAT(r.kind, ':', r.amount, ':', r.status, ':', r.business_date) FROM acquisition_request r
                JOIN payment_entry e ON e.id = r.payment_entry_id JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ? ORDER BY r.id""", String.class, paymentId);
    }

    /** 결제사 A의 지급 순액과 수수료. 입금 파일은 payout_record에서 만들므로 금액은 여기서 따로 못 박는다. */
    private void assertPayout(LocalDate date, long netAmount, long feeAmount) {
        assertThat(jdbcTemplate.queryForMap("SELECT net_amount, fee_amount FROM payout_record"
                + " WHERE provider = 'A' AND business_date = ?", date))
                .containsEntry("net_amount", netAmount).containsEntry("fee_amount", feeAmount);
    }

    /** 지급 예정일이 되면 그 금액을 입금하고 대사한 뒤, 금액 불일치 이슈가 없었는지 본다. */
    private void depositAndAssertNoAmountMismatch(LocalDate... dates) {
        for (LocalDate date : dates) {
            Map<String, Object> payout = jdbcTemplate.queryForMap("SELECT payout_group_id, expected_date, net_amount"
                    + " FROM payout_record WHERE provider = 'A' AND business_date = ?", date);
            LocalDate expectedDate = LocalDate.parse(payout.get("expected_date").toString());
            importJob.upload(SourceType.DEPOSITS, properties.bankAccountRef(), expectedDate,
                    DepositFile.of(properties.bankAccountRef(), expectedDate)
                            .row("BANK-TX-" + date, PayoutRef.of("A", (String) payout.get("payout_group_id")),
                                    (long) payout.get("net_amount"))
                            .build(), "ops", "테스트");
        }
        for (LocalDate date : dates) {
            reconcile(date);
        }
        assertThat(count("""
                SELECT COUNT(*) FROM reconciliation_issue WHERE issue_type IN ('AMOUNT_MISMATCH',
                    'ACQUISITION_AMOUNT_MISMATCH', 'PAYOUT_GROSS_MISMATCH', 'FEE_MISMATCH', 'DEPOSIT_SHORT',
                    'DEPOSIT_OVER')""")).isZero();
        assertThat(count("SELECT COUNT(*) FROM deposit_record")).isEqualTo(dates.length);
    }

    @Test
    void deferredRefundIsSubmittedAgainBeforeTheChainMovesOn() {
        long example = partiallyCanceledDay();
        takeLedger();

        tick();

        // 첫 청구는 매입만 보내고 환불은 미룬다. 환불이 남아 있어 지급 예정은 기다린다
        assertThat(requestRows(example)).containsExactly("PURCHASE:65000:ACCEPTED:" + DAY);
        assertThat(scheduled(DAY)).doesNotContain("IMPORT_PAYOUTS A");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        testTime.set(day(DAY).nextAttemptAt());

        tick();

        assertThat(requestRows(example)).containsExactly("PURCHASE:65000:ACCEPTED:" + DAY,
                "REFUND:26000:ACCEPTED:" + DAY);
        assertThat(scheduledCount(DAY, JobType.SUBMIT_ACQUISITION, "A")).isEqualTo(2);
        assertThat(scheduled(DAY).lastIndexOf("SUBMIT_ACQUISITION A"))
                .isLessThan(scheduled(DAY).indexOf("IMPORT_PAYOUTS A"));
        assertClosedDay(DAY);
        // 매입 65,000 + 100,000 - 환불 26,000 = 139,000. 수수료는 1.5%를 원 미만 버림: 2,085
        assertPayout(DAY, 136_915, 2_085);
        testTime.advance(Duration.ofDays(1));
        depositAndAssertNoAmountMismatch(DAY);
    }

    @Test
    void refundStillDeferredAtTheDeadlineIsClaimedOnALaterDay() {
        long example = partiallyCanceledDay();
        tick();
        assertThat(requestRows(example)).containsExactly("PURCHASE:65000:ACCEPTED:" + DAY);
        pay("O-N", 100_000);
        takeLedger();
        testTime.set(calendar.endOf(DAY).plus(properties.schedule().submitWait()));

        tick();

        assertThat(scheduledCount(DAY, JobType.SUBMIT_ACQUISITION, "A")).isEqualTo(1);
        assertThat(requestRows(example)).containsExactly("PURCHASE:65000:ACCEPTED:" + DAY);
        assertClosedDay(DAY);
        testTime.advance(Duration.ofHours(10));

        tick();

        assertThat(requestRows(example)).containsExactly("PURCHASE:65000:ACCEPTED:" + DAY,
                "REFUND:26000:ACCEPTED:" + NEXT_DAY);
        // 원장 영업일보다 늦게 매입된 환불은 지금 규칙대로 지연 이슈가 열려, 확인해 닫기 전까지 그 그룹은 마감되지 않는다
        assertThat(jdbcTemplate.queryForList("SELECT issue_type FROM reconciliation_issue WHERE status = 'OPEN'",
                String.class)).containsExactly("ACQUISITION_LATE");
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        closeOpenIssues();
        testTime.set(day(NEXT_DAY).nextAttemptAt());
        tick();
        assertClosedDay(NEXT_DAY);
        // D: 매입 65,000 + 100,000 = 165,000, 수수료 1.5% 원 미만 버림 2,475
        assertPayout(DAY, 162_525, 2_475);
        // D+1: 매입 100,000 - 환불 26,000 = 74,000, 수수료 1,110
        assertPayout(NEXT_DAY, 72_890, 1_110);
        testTime.advance(Duration.ofDays(1));
        depositAndAssertNoAmountMismatch(DAY, NEXT_DAY);
    }

    // ---- 시나리오 ----

    @Test
    void oneTickRunsTheWholeDayInOrderAndFinishes() {
        paidDay();

        DailyChainWorker.TickResult result = tick();

        assertThat(result).isEqualTo(new DailyChainWorker.TickResult(true, 1, 10));
        assertThat(scheduled(DAY)).containsExactlyElementsOf(wholeDay());
        assertThat(jdbcTemplate.queryForList("SELECT DISTINCT triggered_by FROM settlement_job_run", String.class))
                .containsExactly("system:scheduler");
        assertThat(jdbcTemplate.queryForList("SELECT DISTINCT status FROM settlement_job_run", String.class))
                .containsExactly("SUCCEEDED");
        assertThat(run(DAY, 1).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(run(DAY, 1).snapshotHash()).isEqualTo(expectedHash());
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
        assertThat(day(DAY).finishedAt()).isEqualTo(testTime.now());
        assertThat(scheduleStateRow().get("lease_owner")).isNull();
    }

    @Test
    void secondTickAfterDoneStartsNothing() {
        paidDay();
        tick();
        long before = jobRuns();
        testTime.advance(Duration.ofHours(2));

        DailyChainWorker.TickResult result = tick();

        assertThat(result).isEqualTo(new DailyChainWorker.TickResult(true, 0, 0));
        assertThat(jobRuns()).isEqualTo(before);
    }

    @Test
    void dayRowOpensExactlyAtEndPlusStartDelay() {
        paid();
        takeLedger();
        Instant opensAt = calendar.endOf(DAY).plus(properties.schedule().startDelay());

        for (Instant before : List.of(calendar.endOf(DAY).minus(1, ChronoUnit.MICROS),
                opensAt.minus(1, ChronoUnit.MICROS))) {
            testTime.set(before);
            tick();
            assertThat(days.existsById(DAY)).as("%s", before).isFalse();
            assertThat(jobRuns()).as("%s", before).isZero();
        }
        testTime.set(opensAt);
        tick();

        assertThat(day(DAY).openedAt()).isEqualTo(opensAt);
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void failingSubmitOfOneProviderDoesNotStopTheOtherNorReconcileAndClose() {
        paidDay();
        unreachable("B");

        tick();

        List<String> expected = new ArrayList<>(providerSteps("A"));
        expected.add("SUBMIT_ACQUISITION B");
        expected.add("IMPORT_TRANSACTIONS B");
        expected.add("RECONCILE *");
        expected.add("CLOSE_SETTLEMENT *");
        assertThat(scheduled(DAY)).containsExactlyElementsOf(expected);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM settlement_job_run"
                + " WHERE job_type = 'SUBMIT_ACQUISITION' AND scope = 'B'", String.class)).isEqualTo("SUCCEEDED");
        assertThat(requestStatus(requestIdOf("O-B"))).isEqualTo("UNKNOWN");
        assertThat(itemProviders(run(DAY, 1).id())).containsExactly("A");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(DAY).attempts()).isEqualTo(1);
        assertThat(day(DAY).lastDetail())
                .contains("B:SUBMIT=RUN", "B:PAYOUTS=WAITING(SUBMIT_PENDING)",
                        "B:ACQUISITIONS=WAITING(PAYOUTS_PENDING)")
                .doesNotContain("A:", requestIdOf("O-B"), "80000");
    }

    @Test
    void recoveredProviderIsConfirmedInTheNextRevision() {
        paidDay();
        unreachable("B");
        tick();
        long first = run(DAY, 1).id();
        List<Map<String, Object>> firstRows = storedRows(first);
        assertThat(day(DAY).lastDetail()).contains("B:");
        int before = scheduled(DAY).size();
        TestGatewayFaults.heal(settlementGateway);
        testTime.set(day(DAY).nextAttemptAt());

        tick();

        assertThat(scheduled(DAY).subList(before, scheduled(DAY).size())).containsExactly("SUBMIT_ACQUISITION B",
                "IMPORT_PAYOUTS B", "IMPORT_ACQUISITIONS B", "RECONCILE *", "CLOSE_SETTLEMENT *");
        assertThat(run(DAY, 2).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(itemProviders(run(DAY, 2).id())).containsExactly("B");
        assertThat(storedRows(first)).isEqualTo(firstRows);
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
        assertThat(day(DAY).lastDetail()).isNull();
    }

    @Test
    void retriesBackOffAndNothingRunsBeforeTheNextAttempt() {
        paidDay();
        unreachable("B");
        List<Duration> expected = new ArrayList<>();
        for (int minutes : new int[] {1, 2, 4, 8, 16, 32, 60, 60}) {
            expected.add(Duration.ofMinutes(minutes));
        }
        List<Duration> intervals = new ArrayList<>();

        for (int attempt = 1; attempt <= expected.size(); attempt++) {
            long before = jobRuns();
            tick();
            assertThat(day(DAY).attempts()).isEqualTo(attempt);
            assertThat(jobRuns()).isGreaterThan(before);
            intervals.add(Duration.between(testTime.now(), day(DAY).nextAttemptAt()));

            long afterAttempt = jobRuns();
            testTime.set(day(DAY).nextAttemptAt().minus(1, ChronoUnit.MICROS));
            assertThat(tick().daysAttempted()).isZero();
            assertThat(jobRuns()).isEqualTo(afterAttempt);
            testTime.set(day(DAY).nextAttemptAt());
        }

        assertThat(intervals).containsExactlyElementsOf(expected);
    }

    @Test
    void neverAcceptedRequestHoldsPayoutsUntilDeadlineThenShowsUpLate() {
        paidDay();
        String requestId = requestIdOf("O-B");
        TestGatewayFaults.neverReaches(settlementGateway, submission -> submission.requestId().equals(requestId));

        tick();
        testTime.set(day(DAY).nextAttemptAt());
        tick();

        assertThat(jdbcTemplate.queryForList("SELECT summary FROM settlement_job_run"
                + " WHERE job_type = 'SUBMIT_ACQUISITION' AND scope = 'B' AND status = 'SUCCEEDED'", String.class))
                .hasSize(2).allSatisfy(summary -> assertThat(summary).contains("\"unknown\":1"));
        assertThat(scheduledCount(DAY, JobType.IMPORT_PAYOUTS, "B")).isZero();

        // D의 기한이 지났고 D+1은 아직 열리지 않는 시각
        testTime.set(calendar.endOf(NEXT_DAY).plus(Duration.ofMinutes(5)));
        tick();

        assertThat(scheduledCount(DAY, JobType.SUBMIT_ACQUISITION, "B")).isEqualTo(2);
        assertThat(scheduledCount(DAY, JobType.IMPORT_PAYOUTS, "B")).isEqualTo(1);
        assertThat(scheduledCount(DAY, JobType.IMPORT_ACQUISITIONS, "B")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT reason FROM settlement_job_run"
                + " WHERE job_type = 'IMPORT_PAYOUTS' AND scope = 'B'", String.class))
                .isEqualTo("일별 체인 2026-12-16: 청구 미완, 기한 경과");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);

        TestGatewayFaults.heal(settlementGateway);
        testTime.set(calendar.endOf(NEXT_DAY).plus(Duration.ofHours(10)));
        tick();

        assertThat(requestStatus(requestId)).isEqualTo("ACCEPTED");
        assertThat(openIssues("ACQUISITION_LATE")).isEqualTo(1);
        assertThat(closeEvaluator.evaluate(NEXT_DAY).candidates())
                .extracting(candidate -> candidate.key().provider(), candidate -> candidate.decision().disposition(),
                        candidate -> candidate.decision().reason())
                .containsExactly(tuple("B", TargetDisposition.EXCLUDED, ExclusionReason.OPEN_ISSUE));
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
    }

    @Test
    void acceptedRequestWithLostResponseIsNotLateAfterDeadline() {
        paidDay();
        String requestId = requestIdOf("O-B");
        TestGatewayFaults.losesResponseAfterAccepting(settlementGateway,
                submission -> submission.requestId().equals(requestId));

        tick();

        // 결제사는 접수했고 우리 청구는 UNKNOWN이다
        assertThat(mockGatewayB.stats().acquisitionAcceptedCount()).isEqualTo(1);
        assertThat(requestStatus(requestId)).isEqualTo("UNKNOWN");
        assertThat(scheduledCount(DAY, JobType.IMPORT_PAYOUTS, "B")).isZero();

        testTime.set(calendar.endOf(NEXT_DAY).plus(Duration.ofMinutes(5)));
        tick();

        assertThat(scheduledCount(DAY, JobType.SUBMIT_ACQUISITION, "B")).isEqualTo(1);
        assertThat(scheduledCount(DAY, JobType.IMPORT_PAYOUTS, "B")).isEqualTo(1);
        assertThat(scheduledCount(DAY, JobType.IMPORT_ACQUISITIONS, "B")).isEqualTo(1);

        TestGatewayFaults.heal(settlementGateway);
        testTime.set(calendar.endOf(NEXT_DAY).plus(Duration.ofHours(10)));
        tick();

        assertThat(requestStatus(requestId)).isEqualTo("ACCEPTED");
        assertThat(mockGatewayB.stats().acquisitionAcceptedCount()).isEqualTo(1);
        assertThat(openIssues("ACQUISITION_LATE")).isZero();
        assertThat(jdbcTemplate.queryForList("SELECT business_date FROM acquisition_record"
                + " WHERE request_id = ?", LocalDate.class, requestId)).containsExactly(DAY);
        assertThat(jdbcTemplate.queryForObject("SELECT payout_group_id FROM acquisition_record"
                + " WHERE request_id = ?", String.class, requestId))
                .isEqualTo(jdbcTemplate.queryForObject("SELECT payout_group_id FROM payout_record"
                        + " WHERE provider = 'B'", String.class));
    }

    @Test
    void providerWithoutLedgerEntriesStillSubmitsOnceAndLoadsEmptyFiles() {
        payB("");
        takeLedger();
        nextDay();

        tick();

        assertThat(scheduled(DAY)).containsSubsequence(providerSteps("A"));
        assertThat(scheduledCount(DAY, JobType.SUBMIT_ACQUISITION, "A")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT summary FROM settlement_job_run"
                + " WHERE job_type = 'SUBMIT_ACQUISITION' AND scope = 'A'", String.class)).contains("\"created\":0");
        assertThat(jdbcTemplate.queryForList("SELECT source_type FROM import_file"
                + " WHERE source = 'A' AND business_date = ? AND status = 'LOADED' ORDER BY source_type",
                String.class, DAY)).containsExactly("ACQUISITIONS", "PAYOUTS", "TRANSACTIONS");
        assertThat(count("SELECT COUNT(*) FROM reconciliation_issue WHERE issue_type = 'SOURCE_FILE_MISSING'"
                + " AND status = 'OPEN'")).isZero();
    }

    @Test
    void catchUpOfLaterStepsFinishesThreeDaysInOrder() {
        List<LocalDate> dates = List.of(DAY, NEXT_DAY, THIRD_DAY);
        for (int i = 0; i < dates.size(); i++) {
            payA("-" + i);
            payB("-" + i);
            nextDay();
            submit(dates.get(i));
        }

        takeLedger();

        DailyChainWorker.TickResult result = tick();

        assertThat(result.daysAttempted()).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM settlement_job_run"
                + " WHERE triggered_by = 'system:scheduler' AND job_type = 'SUBMIT_ACQUISITION'")).isZero();
        assertThat(jdbcTemplate.queryForList("SELECT business_date FROM settlement_job_run"
                + " WHERE triggered_by = 'system:scheduler' ORDER BY id", LocalDate.class))
                .isSorted();
        dates.forEach(this::assertClosedDay);
        assertThat(openIssues("ACQUISITION_LATE")).isZero();
    }

    @Test
    void catchUpOfEverythingLeavesLateGroupForManualClose() {
        for (int i = 0; i < 3; i++) {
            payA("-" + i);
            payB("-" + i);
            nextDay();
        }

        takeLedger();

        tick();

        for (LocalDate date : List.of(DAY, NEXT_DAY)) {
            assertThat(scheduledCount(date, JobType.SUBMIT_ACQUISITION, "A")).isZero();
            assertThat(scheduledCount(date, JobType.SUBMIT_ACQUISITION, "B")).isZero();
            assertThat(day(date).status()).isEqualTo(ScheduleDayStatus.DONE);
        }
        assertThat(count("SELECT COUNT(*) FROM acquisition_request WHERE business_date = ?", THIRD_DAY))
                .isEqualTo(6);
        assertThat(openIssues("ACQUISITION_LATE")).isPositive();
        assertThat(closeEvaluator.evaluate(THIRD_DAY).candidates())
                .isNotEmpty()
                .allSatisfy(candidate -> assertThat(candidate.decision().reason())
                        .isEqualTo(ExclusionReason.OPEN_ISSUE));
        assertThat(runs.findAll()).isEmpty();
        assertThat(day(THIRD_DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(THIRD_DAY).lastDetail()).contains("excluded=2");

        closeOpenIssues();
        testTime.set(day(THIRD_DAY).nextAttemptAt());
        tick();

        assertThat(run(THIRD_DAY, 1).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(day(THIRD_DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
        assertThat(runs.findAll()).hasSize(1);
    }

    @Test
    void dayFallingOutOfLookbackExpires() {
        paidDay();
        unreachable("B");
        DailyChainWorker narrow = withSchedule(DAY, Duration.ofHours(24), 2);
        narrow.runOnce("narrow");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        long runsOfDay = count("SELECT COUNT(*) FROM settlement_job_run WHERE business_date = ?", DAY);
        testTime.advance(Duration.ofDays(3));

        narrow.runOnce("narrow");

        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.EXPIRED);
        assertThat(day(DAY).finishedAt()).isEqualTo(testTime.now());
        assertThat(count("SELECT COUNT(*) FROM settlement_job_run WHERE business_date = ?", DAY))
                .isEqualTo(runsOfDay);
        assertThat(days.existsById(NEXT_DAY)).isFalse();
        for (LocalDate date : List.of(THIRD_DAY, DAY.plusDays(3))) {
            assertThat(days.existsById(date)).isTrue();
            assertThat(scheduled(date)).isNotEmpty();
        }
    }

    @Test
    void daysBeforeStartDateAreNeverOpened() {
        paid();
        nextDay();
        payA("-next");
        payB("-next");
        takeLedger();
        settle(DAY);
        manualClose(DAY);
        nextDay();
        DailyChainWorker fromNextDay = withSchedule(NEXT_DAY, Duration.ofHours(24), 7);
        // D+1의 청구는 D+1의 것만 새로 만든다. 감시의 기준일도 시작 영업일부터다
        watch = new PrematurePayoutWatch(jdbcTemplate, calendar, testTime.clock(), NEXT_DAY, Duration.ofHours(24));

        fromNextDay.runOnce("from-next-day");

        assertThat(days.existsById(DAY)).isFalse();
        assertThat(scheduled(DAY)).isEmpty();
        assertThat(scheduled(NEXT_DAY)).containsExactlyElementsOf(wholeDay());
        assertClosedDay(NEXT_DAY);
    }

    @Test
    void manuallyRunStepsAreNotRepeated() {
        paidDay();
        settle(DAY);

        tick();

        assertThat(scheduled(DAY)).containsExactly("CLOSE_SETTLEMENT *");
        assertThat(run(DAY, 1).snapshotHash()).isEqualTo(expectedHash());
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void interruptedCloseIsResumedAndOtherDaysContinue() throws Exception {
        paid();
        nextDay();
        payA("-next");
        takeLedger();
        settle(DAY);
        Hold hold = new Hold();
        doAnswer(invocation -> {
            hold.pause();
            return null;
        }).when(hooks).afterCloseChunkCommitted(anyLong(), eq(0));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> dead = executor.submit(() -> manualClose(DAY));
            hold.awaitHeld();
            // 작업 lease(10분)를 넘겨 D+2로 옮긴다. 멈춘 실행은 죽은 것으로 본다
            nextDay();

            tick();

            assertThat(run(DAY, 1).status()).isEqualTo(SettlementRunStatus.CLOSED);
            assertThat(run(DAY, 1).snapshotHash()).isEqualTo(expectedHash());
            assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
            assertThat(scheduled(NEXT_DAY)).containsSubsequence(providerSteps("A"));
            assertClosedDay(NEXT_DAY);
            hold.release();
            assertThatThrownBy(() -> result(dead))
                    .hasCauseInstanceOf(RunLostException.class);
        } finally {
            hold.release();
            executor.shutdownNow();
        }
    }

    @Test
    void failingResumeBacksOffAndNeverAborts() {
        paidDay();
        settle(DAY);
        long runId = interruptedClose(DAY);
        failEveryCloseChunk();
        long before = closeRuns();

        tick();

        assertThat(closeRuns()).isEqualTo(before + 1);
        List<Duration> intervals = new ArrayList<>();
        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(attempt);
            Instant nextAt = scheduleState.resumeNextAt(runId).orElseThrow();
            intervals.add(Duration.between(testTime.now(), nextAt));
            testTime.set(nextAt.minus(1, ChronoUnit.MICROS));
            assertThat(tick().jobsStarted()).isZero();
            assertThat(closeRuns()).isEqualTo(before + attempt);
            testTime.set(nextAt);
            tick();
            assertThat(closeRuns()).isEqualTo(before + attempt + 1);
        }
        assertThat(intervals).containsExactly(Duration.ofMinutes(1), Duration.ofMinutes(2), Duration.ofMinutes(4));
        assertThat(runs.findAll()).extracting(SettlementRun::status).containsExactly(SettlementRunStatus.PREPARED);
        assertThat(scheduledCount(DAY, JobType.RECONCILE, "*")).isZero();

        healHooks();
        testTime.set(scheduleState.resumeNextAt(runId).orElseThrow());
        tick();

        assertThat(run(DAY, 1).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(scheduleStateRow().get("resume_settlement_run_id")).isNull();
        assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(0);
    }

    @Test
    void stuckResumeIsVisibleWithoutAnyDayRow() {
        paidDay();
        settle(DAY);
        long runId = interruptedClose(DAY);
        failEveryCloseChunk();
        jdbcTemplate.update("DELETE FROM settlement_schedule_day");
        testTime.advance(Duration.ofMinutes(1));

        tick();

        assertThat(scheduleStateRow().get("resume_settlement_run_id")).isEqualTo(runId);
        assertThat(count("SELECT COUNT(*) FROM settlement_schedule_day")).isZero();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SettlementProperties.Schedule base = properties.schedule();
        SettlementProperties.Schedule enabled = new SettlementProperties.Schedule(true, DAY, base.pollInterval(),
                base.startDelay(), base.submitWait(), base.lookbackDays(), base.retryMin(), base.retryMax(),
                base.lease());
        new SettlementSnapshot(new SnapshotJdbc(dataSource), registry, calendar, enabled).refresh(testTime.now());
        assertThat(MeterProbe.gauge(registry, "settlement.schedule.missing.days").orElseThrow()).isPositive();
        assertThat(MeterProbe.gauge(registry, "settlement.close.prepared.age")).hasValue(60);
    }

    @Test
    void backoffOfAnAbortedRunDoesNotDelayTheNextPreparedRun() {
        paidDay();
        settle(DAY);
        long first = interruptedClose(DAY);
        failEveryCloseChunk();
        for (int attempt = 1; attempt <= 5; attempt++) {
            tick();
            testTime.set(scheduleState.resumeNextAt(first).orElseThrow());
        }
        testTime.set(testTime.now().minus(Duration.ofMinutes(10)));
        assertThat(scheduleState.resumeNextAt(first).orElseThrow()).isAfter(testTime.now());
        healHooks();
        aborter.abort(first, "다시 준비", "op");
        long second = interruptedClose(DAY);
        failEveryCloseChunk();
        long before = closeRuns();

        tick();

        assertThat(closeRuns()).isEqualTo(before + 1);
        assertThat(scheduleStateRow().get("resume_settlement_run_id")).isEqualTo(second);
        assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(1);
        healHooks();
        testTime.set(scheduleState.resumeNextAt(second).orElseThrow());
        tick();
        assertThat(runs.findById(second).orElseThrow().status()).isEqualTo(SettlementRunStatus.CLOSED);
    }

    @Test
    void lateTickForAnAbortedRunCannotWipeOrOverwriteTheNewRunsBackoff() throws Exception {
        paidDay();
        settle(DAY);
        long first = interruptedClose(DAY);
        Hold hold = new Hold();
        doAnswer(invocation -> {
            hold.pause();
            return null;
        }).when(hooks).afterPreparedRunRead(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DailyChainWorker.TickResult> late = executor.submit(() -> worker.runOnce("late"));
            hold.awaitHeld();
            expireScheduleLease();
            aborter.abort(first, "다시 준비", "op");
            long second = interruptedClose(DAY);
            failEveryCloseChunk();
            worker.runOnce("current");
            Map<String, Object> saved = scheduleStateRow();
            assertThat(saved.get("resume_settlement_run_id")).isEqualTo(second);
            assertThat(saved.get("resume_attempts")).isEqualTo(1);
            long before = closeRuns();

            hold.release();
            // lease를 잃었으므로 이어 가기를 부르지 않고 영업일도 보지 않는다
            assertThat(result(late)).isEqualTo(new DailyChainWorker.TickResult(true, 0, 0));

            assertThat(closeRuns()).isEqualTo(before);
            assertThat(scheduleStateRow()).isEqualTo(saved);
            Instant now = testTime.now();
            assertThat(scheduleState.recordResumeFailure(first, now, Duration.ofMinutes(1), Duration.ofHours(1)))
                    .isEqualTo(now);
            scheduleState.clearResumeFailures(first);
            assertThat(scheduleStateRow()).isEqualTo(saved);

            healHooks();
            testTime.set(scheduleState.resumeNextAt(second).orElseThrow());
            tick();
        } finally {
            hold.release();
            executor.shutdownNow();
        }
    }

    @Test
    void preparedRunReplacedByOtherDayRunIsNotCountedAsAResumeFailure() {
        paid();
        nextDay();
        submit(DAY);
        payA("-next");
        takeLedger();
        nextDay();
        download(DAY);
        settle(NEXT_DAY);
        reconcile(DAY);
        long first = interruptedClose(DAY);
        doAnswer(invocation -> {
            aborter.abort(first, "다른 날", "op");
            doThrow(new IllegalStateException("중단")).doCallRealMethod()
                    .when(hooks).afterClosePrepared(anyLong());
            assertThatThrownBy(() -> manualClose(NEXT_DAY)).hasMessage("중단");
            return null;
        }).when(hooks).afterPreparedRunRead(first);

        DailyChainWorker.TickResult result = tick();

        assertThat(result.jobsStarted()).isZero();
        assertThat(runs.findById(first).orElseThrow().status()).isEqualTo(SettlementRunStatus.ABORTED);
        assertThat(runs.findPrepared()).get().extracting(SettlementRun::businessDate).isEqualTo(NEXT_DAY);
        assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(0);
        assertThat(scheduleStateRow().get("resume_settlement_run_id")).isNull();
        assertThat(scheduled(DAY)).isEmpty();
        assertThat(scheduled(NEXT_DAY)).isEmpty();

        healHooks();
        tick();

        assertClosedDay(NEXT_DAY);
    }

    @Test
    void failureOfCloseThatLeftNoRunIsWrittenToDetail() {
        paidDay();
        doThrow(new IllegalStateException("준비 실패")).when(hooks).beforeClosePrepareCommit(DAY);

        tick();

        assertThat(runs.findAll()).isEmpty();
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(DAY).attempts()).isEqualTo(1);
        assertThat(day(DAY).lastDetail()).isEqualTo("failed=CLOSE_SETTLEMENT!INTERNAL_ERROR");
        healHooks();
    }

    @Test
    void failureOfReconcileIsWrittenAfterUnmetConditions() {
        paidDay();
        doThrow(new IllegalStateException("대사 실패")).when(hooks).beforeIssueWrite(anyLong());

        tick();

        assertThat(day(DAY).lastDetail())
                .startsWith("unmet=NO_RECONCILE_OF_DATE")
                .endsWith(";failed=RECONCILE!INTERNAL_ERROR");
        healHooks();
    }

    @Test
    void closeLeavingPreparedRunEndsTheTickWithoutChargingLaterDays() {
        paid();
        takeLedger();
        nextDay();
        submit(DAY);
        nextDay();
        doThrow(new IllegalStateException("중단")).doCallRealMethod().when(hooks).afterClosePrepared(anyLong());

        tick();

        long runId = runs.findPrepared().orElseThrow().id();
        assertThat(scheduled(NEXT_DAY)).isEmpty();
        assertThat(day(NEXT_DAY).attempts()).isZero();
        assertThat(day(DAY).attempts()).isEqualTo(1);
        assertThat(day(DAY).nextAttemptAt()).isEqualTo(testTime.now().plus(Duration.ofMinutes(1)));
        assertThat(day(DAY).lastDetail())
                .endsWith("prepared=" + runId + ";failed=CLOSE_SETTLEMENT!INTERNAL_ERROR");
        assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(1);
        assertThat(scheduleState.resumeNextAt(runId)).contains(testTime.now().plus(Duration.ofMinutes(1)));
        long before = closeRuns();

        assertThat(tick().jobsStarted()).isZero();
        assertThat(closeRuns()).isEqualTo(before);

        testTime.advance(Duration.ofMinutes(1));
        tick();

        assertThat(run(DAY, 1).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
        assertThat(scheduled(NEXT_DAY)).isNotEmpty();
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void preparedRunOfAnotherOperatorAfterAFailedCloseIsNotChargedToTheSchedule() {
        paid();
        takeLedger();
        nextDay();
        submit(DAY);
        nextDay();
        // 스케줄의 마감이 회차 없이 실패한 직후 사람이 같은 영업일의 마감을 준비하고 중단한다
        doAnswer(invocation -> {
            interruptedClose(DAY);
            throw new IllegalStateException("준비 실패");
        }).doCallRealMethod().when(closeJob).run(eq(DAY), eq(JobRequest.SCHEDULER), anyString());

        tick();

        long runId = runs.findPrepared().orElseThrow().id();
        assertThat(runs.findPrepared().orElseThrow().preparedBy()).isEqualTo("closer");
        assertThat(day(DAY).attempts()).isZero();
        assertThat(day(DAY).nextAttemptAt()).isEqualTo(testTime.now());
        assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(0);
        assertThat(scheduleStateRow().get("resume_settlement_run_id")).isNull();
        assertThat(scheduled(NEXT_DAY)).isEmpty();

        tick();

        assertThat(runs.findById(runId).orElseThrow().status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void preparedRunOfAnotherScheduleTickIsNotChargedToTheTickThatLostItsLease() {
        paidDay();
        AtomicBoolean first = new AtomicBoolean(true);
        // 이 주기의 마감이 회차 없이 실패한 직후 lease가 넘어가고, 다른 스케줄 주기가 회차를 준비하고 중단한다
        doAnswer(invocation -> {
            if (!first.getAndSet(false)) {
                return invocation.callRealMethod();
            }
            expireScheduleLease();
            Instant now = testTime.now();
            assertThat(scheduleState.acquireLease("other", now, now.plusSeconds(600))).isTrue();
            doThrow(new IllegalStateException("중단")).doCallRealMethod()
                    .when(hooks).afterCloseChunkCommitted(anyLong(), eq(0));
            assertThatThrownBy(() -> closeJob.run(DAY, JobRequest.SCHEDULER, "다른 주기")).hasMessage("중단");
            throw new IllegalStateException("준비 실패");
        }).when(closeJob).run(eq(DAY), eq(JobRequest.SCHEDULER), anyString());

        tick();

        assertThat(runs.findPrepared().orElseThrow().preparedBy()).isEqualTo(JobRequest.SCHEDULER);
        assertThat(day(DAY).attempts()).isZero();
        assertThat(day(DAY).lastAttemptAt()).isNull();
        assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(0);
        assertThat(scheduleStateRow().get("resume_settlement_run_id")).isNull();
        assertThat(scheduleStateRow().get("lease_owner")).isEqualTo("other");
    }

    @Test
    void closeThatCouldNotStartIsBusyEvenIfAPreparedRunNowExists() throws Exception {
        paidDay();
        Hold hold = new Hold();
        doAnswer(invocation -> {
            hold.pause();
            return null;
        }).when(hooks).afterClosePrepared(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            List<Future<?>> human = new ArrayList<>();
            onStep((date, scope, type) -> {
                if (type == JobType.CLOSE_SETTLEMENT) {
                    human.add(executor.submit(() -> manualClose(DAY)));
                    hold.awaitHeld();
                }
            });

            tick();

            assertThat(runs.findPrepared()).isPresent();
            assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
            assertThat(day(DAY).attempts()).isZero();
            assertThat(day(DAY).nextAttemptAt()).isEqualTo(testTime.now());
            assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(0);
            assertThat(scheduleStateRow().get("resume_settlement_run_id")).isNull();
            assertThat(scheduledCount(DAY, JobType.CLOSE_SETTLEMENT, "*")).isZero();

            hold.release();
            result(human.getFirst());
            assertThat(run(DAY, 1).status()).isEqualTo(SettlementRunStatus.CLOSED);
        } finally {
            hold.release();
            executor.shutdownNow();
        }
    }

    @Test
    void manuallyInterruptedCloseIsResumedOrEndsTheTickWhenFoundMidway() {
        paidDay();
        settle(DAY);
        doThrow(new IllegalStateException("중단")).doCallRealMethod().when(hooks).afterClosePrepared(anyLong());
        assertThatThrownBy(() -> manualClose(DAY)).hasMessage("중단");

        tick();

        assertThat(scheduled(DAY)).containsExactly("CLOSE_SETTLEMENT *");
        assertClosedDay(DAY);

        // 주기 도중에 생긴 경우: D+1의 첫 단계 직전에 사람이 D+2의 마감을 준비해 중단한다
        assertLedgerUnchanged();
        payA("-next");
        nextDay();
        submit(NEXT_DAY);
        payB("-third");
        takeLedger();
        nextDay();
        settle(THIRD_DAY);
        AtomicBoolean once = new AtomicBoolean(true);
        onStep((date, scope, type) -> {
            if (date.equals(NEXT_DAY) && once.compareAndSet(true, false)) {
                reconcile(THIRD_DAY);
                doThrow(new IllegalStateException("중단")).doCallRealMethod()
                        .when(hooks).afterClosePrepared(anyLong());
                assertThatThrownBy(() -> manualClose(THIRD_DAY)).hasMessage("중단");
            }
        });

        tick();

        assertThat(runs.findPrepared()).get().extracting(SettlementRun::businessDate).isEqualTo(THIRD_DAY);
        assertThat(day(NEXT_DAY).attempts()).isZero();
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(NEXT_DAY).lastAttemptAt()).isEqualTo(testTime.now());
        assertThat(scheduled(NEXT_DAY)).isEmpty();
        assertThat(day(THIRD_DAY).attempts()).isZero();
        assertThat(day(THIRD_DAY).lastAttemptAt()).isNull();

        healHooks();
        tick();

        assertClosedDay(THIRD_DAY);
    }

    @Test
    void preparedRunAppearingAfterTheScheduledCloseDoesNotChargeAnAttempt() {
        paid();
        inflatePayoutOfB(DAY);
        nextDay();
        submit(DAY);
        payA("-next");
        nextDay();
        settle(NEXT_DAY);
        takeLedger();
        AtomicInteger reads = new AtomicInteger();
        doAnswer(invocation -> {
            if (invocation.getArgument(0).equals(DAY) && reads.incrementAndGet() == 3) {
                doThrow(new IllegalStateException("중단")).doCallRealMethod()
                        .when(hooks).afterClosePrepared(anyLong());
                assertThatThrownBy(() -> manualClose(NEXT_DAY)).hasMessage("중단");
            }
            return null;
        }).when(hooks).beforeChainDayPlan(any());

        tick();

        assertThat(reads.get()).isEqualTo(3);
        assertThat(run(DAY, 1).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(itemProviders(run(DAY, 1).id())).containsExactly("A");
        assertThat(runs.findPrepared()).get().extracting(SettlementRun::businessDate).isEqualTo(NEXT_DAY);
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(DAY).attempts()).isZero();
        assertThat(scheduled(NEXT_DAY)).isEmpty();
        assertThat(scheduleStateRow().get("resume_attempts")).isEqualTo(0);

        healHooks();
        tick();

        assertClosedDay(NEXT_DAY);
    }

    @Test
    void preparedRunWithAllItemsCommittedDoesNotFinishTheDay() {
        paidDay();
        settle(DAY);
        AtomicBoolean once = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (once.compareAndSet(true, false)) {
                doThrow(new IllegalStateException("중단")).doCallRealMethod()
                        .when(hooks).afterCloseChunkCommitted(anyLong(), eq(1));
                assertThatThrownBy(() -> manualClose(DAY)).hasMessage("중단");
            }
            return null;
        }).when(hooks).beforeChainDayPlan(any());

        tick();

        long runId = runs.findPrepared().orElseThrow().id();
        CloseEvaluation evaluation = closeEvaluator.evaluate(DAY);
        assertThat(evaluation.candidates()).isEmpty();
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(DAY).attempts()).isZero();
        assertThat(scheduled(DAY)).isEmpty();

        aborter.abort(runId, "다시 마감", "op");
        tick();

        assertThat(scheduled(DAY)).containsExactly("CLOSE_SETTLEMENT *");
        assertThat(run(DAY, 2).status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(itemProviders(run(DAY, 2).id())).containsExactly("A", "B");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void resumeOfAbortedRunStartsNothingOutsideTheWindow() {
        paidDay();
        settle(DAY);
        days.openIfAbsent(DAY, testTime.now());
        days.expire(DAY, testTime.now());

        assertAbortedRunIsNotReplaced(worker);

        jdbcTemplate.update("DELETE FROM settlement_schedule_day");
        DailyChainWorker fromNextDay = withSchedule(NEXT_DAY, Duration.ofHours(24), 7);
        assertAbortedRunIsNotReplaced(fromNextDay);
        assertThat(days.existsById(DAY)).isFalse();

        // 포기하지 않으면 범위 밖의 영업일이어도 이어 간다
        healHooks();
        long kept = interruptedClose(DAY);
        fromNextDay.runOnce("from-next-day");
        assertThat(runs.findById(kept).orElseThrow().status()).isEqualTo(SettlementRunStatus.CLOSED);
    }

    private void assertAbortedRunIsNotReplaced(DailyChainWorker target) {
        healHooks();
        long runId = interruptedClose(DAY);
        doAnswer(invocation -> {
            aborter.abort(runId, "운영자 포기", "op");
            return null;
        }).when(hooks).afterPreparedRunRead(runId);
        long before = jobRuns();

        target.runOnce("outside");

        assertThat(runs.findById(runId).orElseThrow().status()).isEqualTo(SettlementRunStatus.ABORTED);
        assertThat(jobRuns()).isEqualTo(before);
        assertThat(runs.findAll()).extracting(SettlementRun::status).containsOnly(SettlementRunStatus.ABORTED);
    }

    @Test
    void manualIssueCloseIsPickedUpAtTheNextAttempt() {
        inflatePayoutOfB(DAY);
        paidDay();

        tick();

        assertThat(openIssues("PAYOUT_GROSS_MISMATCH")).isEqualTo(1);
        assertThat(itemProviders(run(DAY, 1).id())).containsExactly("A");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(DAY).lastDetail()).isEqualTo("excluded=1");
        long before = jobRuns();
        for (int i = 0; i < 3; i++) {
            testTime.set(day(DAY).nextAttemptAt());
            assertThat(tick().daysAttempted()).isEqualTo(1);
        }
        assertThat(jobRuns()).isEqualTo(before);

        closeOpenIssues();
        testTime.set(day(DAY).nextAttemptAt());
        int scheduledBefore = scheduled(DAY).size();
        tick();

        assertThat(scheduled(DAY).subList(scheduledBefore, scheduled(DAY).size()))
                .containsExactly("CLOSE_SETTLEMENT *");
        assertThat(itemProviders(run(DAY, 2).id())).containsExactly("B");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void uploadedDepositTriggersReconcileForAnOpenDay() {
        paidDay();
        tick();
        assertLedgerUnchanged();
        payA("-next");
        payB("-next");
        takeLedger();
        inflatePayoutOfB(NEXT_DAY);
        nextDay();
        tick();
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        testTime.set(day(NEXT_DAY).nextAttemptAt());
        long before = jobRuns();
        tick();
        assertThat(jobRuns()).isEqualTo(before);

        String groupOfA = jdbcTemplate.queryForObject(
                "SELECT payout_group_id FROM settlement_item WHERE provider = 'A' ORDER BY id LIMIT 1",
                String.class);
        LocalDate today = DAY.plusDays(2);
        importJob.upload(SourceType.DEPOSITS, properties.bankAccountRef(), today,
                DepositFile.of(properties.bankAccountRef(), today).row("BT-1", "A:" + groupOfA, 206_850).build(),
                "ops", "테스트");
        testTime.set(day(NEXT_DAY).nextAttemptAt());
        long reconciles = scheduledCount(NEXT_DAY, JobType.RECONCILE, "*");

        tick();

        assertThat(scheduledCount(NEXT_DAY, JobType.RECONCILE, "*")).isEqualTo(reconciles + 1);
    }

    @Test
    void pendingAdjustmentEntersTheNextDaysRun() {
        paidDay();
        tick();
        String groupOfA = groupId("A");
        adjustmentService.record(new AdjustmentService.Command("ADJ-1", "A", groupOfA, null, -1_000, "수기 조정"),
                "op");
        assertLedgerUnchanged();
        payA("-next");
        takeLedger();
        nextDay();

        tick();

        assertThat(jdbcTemplate.queryForList("SELECT i.adjustment_ref FROM settlement_item i"
                + " JOIN settlement_run r ON r.id = i.run_id WHERE r.business_date = ? AND i.kind = 'ADJUSTMENT'",
                String.class, NEXT_DAY)).containsExactly("ADJ-1");
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void adjustmentOnlyDayIsClosedBeforeItIsDone() {
        paidDay();
        tick();
        adjustmentService.record(
                new AdjustmentService.Command("ADJ-1", "A", groupId("A"), null, -1_000, "수기 조정"), "op");
        nextDay();

        tick();

        // 포함될 그룹은 없고 대기 중인 조정만 있는 날이다
        assertThat(scheduled(NEXT_DAY)).contains("CLOSE_SETTLEMENT *");
        assertThat(jdbcTemplate.queryForList("SELECT i.adjustment_ref FROM settlement_item i"
                + " JOIN settlement_run r ON r.id = i.run_id WHERE r.business_date = ? AND r.status = 'CLOSED'",
                String.class, NEXT_DAY)).containsExactly("ADJ-1");
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void adjustmentOnlyDayStaysOpenWhenItsCloseFails() {
        paidDay();
        tick();
        adjustmentService.record(
                new AdjustmentService.Command("ADJ-1", "A", groupId("A"), null, -1_000, "수기 조정"), "op");
        nextDay();
        doThrow(new IllegalStateException("준비 실패")).when(hooks).beforeClosePrepareCommit(NEXT_DAY);

        tick();

        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(NEXT_DAY).attempts()).isEqualTo(1);
        assertThat(day(NEXT_DAY).lastDetail()).contains("failed=CLOSE_SETTLEMENT!INTERNAL_ERROR");
        assertThat(runs.findAll()).extracting(SettlementRun::businessDate).containsExactly(DAY);

        healHooks();
        testTime.set(day(NEXT_DAY).nextAttemptAt());
        tick();

        assertThat(jdbcTemplate.queryForList("SELECT i.adjustment_ref FROM settlement_item i"
                + " JOIN settlement_run r ON r.id = i.run_id WHERE r.business_date = ? AND r.status = 'CLOSED'",
                String.class, NEXT_DAY)).containsExactly("ADJ-1");
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void rejectedPayoutFileBlocksInsteadOfRetrying() {
        tamperPayouts("B", DAY, PAYOUT_MERCHANT_COLUMN, value -> "M999");
        paidDay();

        tick();

        long fileId = count("SELECT id FROM import_file WHERE source_type = 'PAYOUTS' AND source = 'B'"
                + " AND business_date = ? AND status = 'REJECTED'", DAY);
        assertThat(jdbcTemplate.queryForObject("SELECT failure_detail FROM settlement_job_run"
                + " WHERE job_type = 'IMPORT_PAYOUTS' AND scope = 'B'", String.class))
                .contains(DAY.toString(), "MERCHANT_MISMATCH", Long.toString(fileId));
        assertThat(day(DAY).lastDetail())
                .contains("B:PAYOUTS=BLOCKED(REJECTED_FILE)!SOURCE_FILE_REJECTED",
                        "B:ACQUISITIONS=WAITING(PAYOUTS_PENDING)");
        for (int i = 0; i < 4; i++) {
            testTime.advance(Duration.ofHours(1));
            assertThat(tick().daysAttempted()).isEqualTo(1);
        }
        assertThat(scheduledCount(DAY, JobType.IMPORT_PAYOUTS, "B")).isEqualTo(1);
        assertThat(scheduledCount(DAY, JobType.IMPORT_ACQUISITIONS, "B")).isZero();
        assertThat(day(DAY).lastDetail()).contains("B:PAYOUTS=BLOCKED(REJECTED_FILE)");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
    }

    @Test
    void uploadedRejectedFileDoesNotStopTheDownload() {
        paidDay();
        assertThatThrownBy(() -> importJob.upload(SourceType.TRANSACTIONS, "B", DAY,
                "깨진 파일".getBytes(StandardCharsets.UTF_8), "ops", "테스트"))
                .isInstanceOf(SourceFileRejectedException.class);

        tick();

        assertThat(scheduledCount(DAY, JobType.IMPORT_TRANSACTIONS, "B")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM import_file WHERE source_type = 'TRANSACTIONS' AND source = 'B'"
                + " AND business_date = ? AND status = 'LOADED'", DAY)).isEqualTo(1);
        assertClosedDay(DAY);
    }

    @Test
    void stuckLoadingFileBlocksUntilRevalidated() {
        paidDay();
        AtomicBoolean first = new AtomicBoolean(true);
        byte[] tampered = CsvTamper.of(mockGatewayB.settlementFile("transactions", DAY))
                .replace(row -> first.getAndSet(false), row -> {
                    List<String> copy = new ArrayList<>(row);
                    copy.set(TRANSACTION_AMOUNT_COLUMN,
                            Long.toString(Long.parseLong(copy.get(TRANSACTION_AMOUNT_COLUMN)) + 100));
                    return copy;
                })
                .build();
        doThrow(new IllegalStateException("중단")).doCallRealMethod()
                .when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> importJob.upload(SourceType.TRANSACTIONS, "B", DAY, tampered, "ops", "테스트"))
                .hasMessage("중단");
        long fileId = count("SELECT id FROM import_file WHERE status = 'LOADING'");
        SourceFileFixtures.rejectContent(parser, tampered, RejectReason.HEADER_MISMATCH);

        tick();

        assertThat(scheduledCount(DAY, JobType.IMPORT_TRANSACTIONS, "B")).isEqualTo(1);
        Map<String, Object> failed = jdbcTemplate.queryForMap("SELECT status, failure_code, failure_detail"
                + " FROM settlement_job_run WHERE triggered_by = 'system:scheduler'"
                + " AND job_type = 'IMPORT_TRANSACTIONS' AND scope = 'B'");
        assertThat(failed.get("status")).isEqualTo("FAILED");
        assertThat(failed.get("failure_code")).isEqualTo("SOURCE_FILE_REJECTED");
        assertThat((String) failed.get("failure_detail")).contains(Long.toString(fileId));
        assertThat(SourceFileFixtures.row(jdbcTemplate, fileId).get("reject_reason")).isNotNull();

        nextDay();
        tick();

        assertThat(scheduledCount(DAY, JobType.IMPORT_TRANSACTIONS, "B")).isEqualTo(1);
        assertThat(scheduledCount(NEXT_DAY, JobType.IMPORT_TRANSACTIONS, "B")).isZero();
        assertThat(day(NEXT_DAY).lastDetail()).contains("B:TRANSACTIONS=BLOCKED(STUCK_LOADING_FILE)");

        assertThatThrownBy(() -> importJob.revalidate(fileId, "ops", "재검증"))
                .isInstanceOf(SourceFileRejectedException.class);
        assertThat(SourceFileFixtures.row(jdbcTemplate, fileId).get("status")).isEqualTo("REJECTED");
        testTime.advance(Duration.ofHours(2));
        tick();

        assertThat(scheduledCount(DAY, JobType.IMPORT_TRANSACTIONS, "B")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM import_file WHERE source_type = 'TRANSACTIONS' AND source = 'B'"
                + " AND business_date = ? AND status = 'LOADED'", DAY)).isEqualTo(1);
    }

    @Test
    void rejectionIsRememberedEvenWhenTheRunFailedForAnotherReason() {
        paidDay();
        doReturn(new SettlementFileResult.Unavailable("원천 장애")).when(settlementGateway)
                .download(eq("B"), eq("transactions"), eq(DAY), anyLong());
        SourceFileFixtures.rejectWhen(parser, SourceType.TRANSACTIONS, "B", NEXT_DAY, RejectReason.HEADER_MISMATCH);
        nextDay();

        tick();

        assertThat(jdbcTemplate.queryForObject("SELECT failure_code FROM settlement_job_run"
                + " WHERE job_type = 'IMPORT_TRANSACTIONS' AND scope = 'B' AND business_date = ?", String.class,
                NEXT_DAY)).isEqualTo("SETTLEMENT_SOURCE_UNAVAILABLE");
        for (int i = 0; i < 3; i++) {
            testTime.advance(Duration.ofHours(1));
            tick();
        }
        assertThat(scheduledCount(NEXT_DAY, JobType.IMPORT_TRANSACTIONS, "B")).isEqualTo(1);
        assertThat(day(NEXT_DAY).lastDetail()).contains("B:TRANSACTIONS=BLOCKED(REJECTED_FILE)");
        assertThat(scheduledCount(DAY, JobType.IMPORT_TRANSACTIONS, "B")).isGreaterThan(1);
    }

    @Test
    void busyStepIsNotCountedAsAnAttempt() throws Exception {
        paidDay();
        Hold hold = new Hold();
        doAnswer(invocation -> {
            hold.pause();
            return null;
        }).when(hooks).beforeIssueWrite(anyLong());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> human = executor.submit(() -> reconcile(DAY));
            hold.awaitHeld();

            DailyChainWorker.TickResult result = tick();

            assertThat(result).isEqualTo(new DailyChainWorker.TickResult(true, 1, 0));
            assertThat(day(DAY).attempts()).isZero();
            assertThat(day(DAY).nextAttemptAt()).isEqualTo(testTime.now());
            assertThat(day(DAY).lastAttemptAt()).isEqualTo(testTime.now());
            assertThat(scheduled(DAY)).isEmpty();

            hold.release();
            result(human);
            tick();

            assertClosedDay(DAY);
        } finally {
            hold.release();
            executor.shutdownNow();
        }
    }

    @Test
    void busyAfterAStepThatSucceededWithoutFinishingIsCountedSoItBacksOff() throws Exception {
        paidDay();
        unreachable("B");
        Hold hold = new Hold();
        doAnswer(invocation -> {
            hold.pause();
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> human = executor.submit(
                    () -> importJob.run(JobType.IMPORT_TRANSACTIONS, DAY, "B", "ops", "테스트"));
            hold.awaitHeld();

            tick();
            tick();
            tick();

            // ①B는 미확정 청구를 남긴 채 성공했다. 되풀이하지 않고 간격을 둔다
            assertThat(jdbcTemplate.queryForList("SELECT summary FROM settlement_job_run"
                    + " WHERE job_type = 'SUBMIT_ACQUISITION' AND scope = 'B' AND status = 'SUCCEEDED'",
                    String.class)).singleElement().asString().contains("\"unknown\":1");
            assertThat(scheduledCount(DAY, JobType.SUBMIT_ACQUISITION, "B")).isEqualTo(1);
            assertThat(scheduledCount(DAY, JobType.IMPORT_TRANSACTIONS, "B")).isZero();
            assertThat(day(DAY).attempts()).isEqualTo(1);
            assertThat(day(DAY).nextAttemptAt()).isEqualTo(testTime.now().plus(properties.schedule().retryMin()));
            assertThat(day(DAY).lastDetail()).contains("B:SUBMIT=RUN", "B:TRANSACTIONS=RUN")
                    .doesNotContain("!");

            hold.release();
            result(human);
        } finally {
            hold.release();
            executor.shutdownNow();
        }
    }

    @Test
    void busyAfterAFailedStepIsCountedSoFailedRunsBackOff() throws Exception {
        paidDay();
        doThrow(new IllegalStateException("전송 실패")).when(settlementGateway)
                .submit(argThat(submission -> submission != null && submission.provider().equals("B")));
        Hold hold = new Hold();
        doAnswer(invocation -> {
            hold.pause();
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            // 사람의 긴 적재가 B의 뒤 단계를 배타로 막는다
            Future<?> human = executor.submit(
                    () -> importJob.run(JobType.IMPORT_TRANSACTIONS, DAY, "B", "ops", "테스트"));
            hold.awaitHeld();

            tick();
            tick();
            tick();

            assertThat(scheduledCount(DAY, JobType.SUBMIT_ACQUISITION, "B")).isEqualTo(1);
            assertThat(scheduledCount(DAY, JobType.IMPORT_TRANSACTIONS, "B")).isZero();
            assertThat(day(DAY).attempts()).isEqualTo(1);
            assertThat(day(DAY).nextAttemptAt()).isAfter(testTime.now());
            assertThat(day(DAY).lastDetail()).contains("B:SUBMIT=RUN!INTERNAL_ERROR", "B:TRANSACTIONS=RUN");

            hold.release();
            result(human);
        } finally {
            hold.release();
            executor.shutdownNow();
        }
    }

    @Test
    void closeInProgressAfterAFailedStepIsCountedAndStillEndsTheTick() {
        paidDay();
        doReturn(new SettlementFileResult.Unavailable("원천 장애")).when(settlementGateway)
                .download(eq("A"), eq("transactions"), eq(DAY), anyLong());
        doThrow(new SettlementCloseInProgressException(1, DAY)).when(settlementGateway)
                .download(eq("B"), eq("transactions"), eq(DAY), anyLong());

        tick();

        assertThat(day(DAY).attempts()).isEqualTo(1);
        assertThat(day(DAY).lastDetail()).contains("A:TRANSACTIONS=RUN!SETTLEMENT_SOURCE_UNAVAILABLE");
        assertThat(scheduledCount(DAY, JobType.IMPORT_PAYOUTS, "B")).isZero();
        assertThat(scheduled(DAY)).doesNotContain("RECONCILE *");
    }

    @Test
    void lostRunIsMarkedAsRunLostInTheDetail() {
        paidDay();
        AtomicBoolean interrupted = new AtomicBoolean();
        doAnswer(invocation -> {
            if (interrupted.compareAndSet(false, true)) {
                testTime.advance(Duration.ofMinutes(11));
                reconcile(DAY);
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());

        tick();

        assertThat(interrupted).isTrue();
        assertThat(day(DAY).lastDetail())
                .contains("A:TRANSACTIONS=RUN!RUN_LOST")
                .doesNotContain("INTERNAL_ERROR");
    }

    @Test
    void concurrentTicksNeverDuplicateOrReorder() throws Exception {
        paidDay();
        Hold hold = new Hold();
        onStep((date, scope, type) -> hold.pause());
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<DailyChainWorker.TickResult> first = executor.submit(() -> worker.runOnce("one"));
            hold.awaitHeld();
            assertThat(worker.runOnce("two").leased()).isFalse();
            assertThat(jobRuns()).isZero();
            hold.release();
            result(first);
        } finally {
            hold.release();
        }
        assertSameAsSingleTick();

        // lease를 강제로 만료시켜 둘 다 돌게 한다
        for (String table : List.of("settlement_item_line", "settlement_item", "settlement_run_target",
                "settlement_run", "reconciliation_issue", "acquisition_record", "provider_transaction_record",
                "payout_record", "import_file", "acquisition_request", "settlement_job_run",
                "settlement_schedule_day")) {
            jdbcTemplate.update("DELETE FROM " + table);
        }
        mockGateway.reset();
        mockGatewayB.reset();
        CyclicBarrier both = new CyclicBarrier(2);
        AtomicInteger arrivals = new AtomicInteger();
        CountDownLatch leaseExpired = new CountDownLatch(1);
        onStep((date, scope, type) -> {
            int arrival = arrivals.incrementAndGet();
            if (arrival == 1) {
                expireScheduleLease();
                leaseExpired.countDown();
            }
            // 두 주기의 첫 단계가 만난 뒤 함께 진행한다
            if (arrival <= 2) {
                both.await(30, TimeUnit.SECONDS);
            }
        });
        // Mock reset이 승인 기록을 지웠으므로 결제도 새로 만든다
        paymentsAgain();
        try {
            Future<DailyChainWorker.TickResult> one = executor.submit(() -> worker.runOnce("one"));
            assertThat(leaseExpired.await(20, TimeUnit.SECONDS)).isTrue();
            Future<DailyChainWorker.TickResult> two = executor.submit(() -> worker.runOnce("two"));
            assertThat(result(one).leased()).isTrue();
            assertThat(result(two).leased()).isTrue();
        } finally {
            executor.shutdownNow();
        }
        for (int i = 0; i < 3 && day(DAY).status() != ScheduleDayStatus.DONE; i++) {
            testTime.set(day(DAY).nextAttemptAt());
            tick();
        }
        assertSameAsSingleTick();
    }

    @Test
    void lateTickCannotReopenOrOverwriteADayAnotherTickFinished() throws Exception {
        paidDay();
        Hold hold = new Hold();
        onStep((date, scope, type) -> hold.pause());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DailyChainWorker.TickResult> late = executor.submit(() -> worker.runOnce("late"));
            hold.awaitHeld();
            expireScheduleLease();
            worker.runOnce("current");
            ScheduleDay finished = day(DAY);
            assertThat(finished.status()).isEqualTo(ScheduleDayStatus.DONE);
            testTime.advance(Duration.ofMinutes(5));
            long before = jobRuns();

            hold.release();
            assertThat(result(late)).isEqualTo(new DailyChainWorker.TickResult(true, 1, 0));
            // lease를 잃은 주기는 판정해 둔 단계를 더 부르지 않는다
            assertThat(jobRuns()).isEqualTo(before);

            ScheduleDay after = day(DAY);
            assertThat(after.status()).isEqualTo(ScheduleDayStatus.DONE);
            assertThat(after.attempts()).isEqualTo(finished.attempts());
            assertThat(after.finishedAt()).isEqualTo(finished.finishedAt());
            assertThat(after.lastAttemptAt()).isEqualTo(finished.lastAttemptAt());
            assertThat(after.nextAttemptAt()).isEqualTo(finished.nextAttemptAt());
            assertThat(after.lastDetail()).isNull();
        } finally {
            hold.release();
            executor.shutdownNow();
        }
    }

    @Test
    void ledgerCommittedAfterTheSubmitIsStillClaimedAndShowsUpLate() {
        // start-delay의 전제가 깨진 경우: D의 시각을 가진 원장이 D의 ①이 성공한 뒤에 커밋된다
        paid();
        nextDay();
        AtomicBoolean once = new AtomicBoolean(true);
        // 감시(onStep)는 이 결제를 넣기 전의 상태를 본다
        onStep((date, scope, type) -> {
            if (date.equals(DAY) && scope.equals("B") && type == JobType.IMPORT_PAYOUTS && once.getAndSet(false)) {
                Instant current = testTime.now();
                testTime.set(TestTime.BASE_TIME);
                payB("-late");
                testTime.set(current);
                takeLedger();
            }
        });

        tick();

        String requestId = requestIdOf("O-B-late");
        assertThat(mockGatewayB.stats().closedThrough()).isEqualTo(DAY);
        assertThat(count("SELECT COUNT(*) FROM acquisition_request WHERE request_id = ?", requestId)).isZero();
        // D는 ①이 다시 실행할 단계가 되어 끝나지 않는다
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.OPEN);
        assertThat(day(DAY).lastDetail()).contains("B:SUBMIT=RUN");

        testTime.set(day(DAY).nextAttemptAt());
        tick();

        // ①의 기한 안이라 D의 다음 시도가 청구한다. D는 닫혔으므로 결제사의 매입 영업일은 D+1이다
        assertThat(requestStatus(requestId)).isEqualTo("ACCEPTED");
        assertThat(jdbcTemplate.queryForList("SELECT business_date FROM acquisition_request WHERE request_id = ?",
                LocalDate.class, requestId)).containsExactly(DAY);

        testTime.set(calendar.endOf(NEXT_DAY).plus(Duration.ofHours(10)));
        tick();

        assertThat(jdbcTemplate.queryForList("SELECT business_date FROM acquisition_record WHERE request_id = ?",
                LocalDate.class, requestId)).containsExactly(NEXT_DAY);
        assertThat(openIssues("ACQUISITION_LATE")).isEqualTo(1);
        assertThat(closeEvaluator.evaluate(NEXT_DAY).candidates())
                .extracting(candidate -> candidate.key().provider(), candidate -> candidate.decision().disposition(),
                        candidate -> candidate.decision().reason())
                .containsExactly(tuple("B", TargetDisposition.EXCLUDED, ExclusionReason.OPEN_ISSUE));
    }

    @Test
    void leaseHeldByAnotherOwnerCannotBeExtended() {
        takeLedger();
        Instant now = testTime.now();
        assertThat(scheduleState.acquireLease("holder", now, now.plusSeconds(60))).isTrue();
        Map<String, Object> held = scheduleStateRow();

        assertThat(scheduleState.extendLease("other", now.plusSeconds(600))).isFalse();

        assertThat(scheduleStateRow()).isEqualTo(held);
        assertThat(scheduleState.extendLease("holder", now.plusSeconds(600))).isTrue();
    }

    @Test
    void laterDayPayoutsWaitForEarlierDaySubmit() {
        watch = watchWaiting(Duration.ofHours(48));
        DailyChainWorker patient = withSchedule(DAY, Duration.ofHours(48), 7);
        paidDay();
        unreachable("B");
        patient.runOnce("patient");
        nextDay();

        patient.runOnce("patient");

        assertThat(days.existsById(NEXT_DAY)).isTrue();
        assertThat(scheduledCount(NEXT_DAY, JobType.IMPORT_TRANSACTIONS, "B")).isEqualTo(1);
        assertThat(scheduledCount(NEXT_DAY, JobType.IMPORT_PAYOUTS, "B")).isZero();
        assertThat(day(NEXT_DAY).lastDetail()).contains("B:PAYOUTS=WAITING(EARLIER_DAY_SUBMIT_PENDING)");

        TestGatewayFaults.heal(settlementGateway);
        testTime.advance(Duration.ofHours(2));
        patient.runOnce("patient");

        assertThat(jdbcTemplate.queryForList("SELECT business_date FROM settlement_job_run"
                + " WHERE job_type = 'IMPORT_PAYOUTS' AND scope = 'B' ORDER BY id", LocalDate.class))
                .containsExactly(DAY, NEXT_DAY);
        assertThat(scheduled(DAY).indexOf("IMPORT_PAYOUTS B"))
                .isGreaterThan(scheduled(DAY).lastIndexOf("SUBMIT_ACQUISITION B"));
    }

    @Test
    void uploadedPayoutIsDownloadedAnywayAndDoesNotLiftEarlierDayProtection() {
        // CH-25: D의 ①B가 끝나기 전에는 내려받지 않고, 업로드한 파일은 ③을 끝내지 않는다
        paidDay();
        unreachable("B");
        uploadEmptyPayoutsOfB();

        tick();

        assertThat(scheduledCount(DAY, JobType.IMPORT_PAYOUTS, "B")).isZero();
        assertThat(mockGatewayB.stats().closedThrough()).isNull();

        TestGatewayFaults.heal(settlementGateway);
        testTime.set(day(DAY).nextAttemptAt());
        tick();

        assertThat(scheduledCount(DAY, JobType.IMPORT_PAYOUTS, "B")).isEqualTo(1);
        assertThat(mockGatewayB.stats().closedThrough()).isEqualTo(DAY);
        assertThat(jdbcTemplate.queryForList("SELECT completeness FROM import_file WHERE source_type ="
                + " 'ACQUISITIONS' AND source = 'B' AND business_date = ?", String.class, DAY))
                .containsExactly("FINAL");
        assertClosedDayWithRevision(DAY, 2);
    }

    @Test
    void uploadedEarlierDayPayoutDoesNotLetTheNextDayDownload() {
        // CH-26: submit-wait 48h, D의 ①B 미완, D의 지급 예정은 업로드만 있다
        watch = watchWaiting(Duration.ofHours(48));
        DailyChainWorker patient = withSchedule(DAY, Duration.ofHours(48), 7);
        paidDay();
        unreachable("B");
        uploadEmptyPayoutsOfB();
        nextDay();

        patient.runOnce("patient");

        assertThat(jdbcTemplate.queryForList("SELECT status FROM import_file WHERE source_type = 'PAYOUTS'"
                + " AND source = 'B' AND business_date = ?", String.class, DAY)).containsExactly("LOADED");
        assertThat(days.existsById(NEXT_DAY)).isTrue();
        assertThat(scheduledCount(NEXT_DAY, JobType.IMPORT_TRANSACTIONS, "B")).isEqualTo(1);
        assertThat(scheduledCount(NEXT_DAY, JobType.IMPORT_PAYOUTS, "B")).isZero();
        assertThat(day(NEXT_DAY).lastDetail()).contains("B:PAYOUTS=WAITING(EARLIER_DAY_SUBMIT_PENDING)");
        assertThat(mockGatewayB.stats().closedThrough()).isNull();
    }

    @Test
    void operatorNamedSchedulerIsDistinguishedFromTheSchedule() {
        paidDay();
        submitJob.run(DAY, "A", "scheduler", "사람의 실행");

        tick();

        assertThat(jdbcTemplate.queryForList("SELECT scope FROM settlement_job_run"
                + " WHERE triggered_by = 'scheduler'", String.class)).containsExactly("A");
        assertThat(count("SELECT COUNT(*) FROM settlement_job_run WHERE triggered_by = 'system:scheduler'"))
                .isEqualTo(jobRuns() - 1);
        assertThat(scheduledCount(DAY, JobType.SUBMIT_ACQUISITION, "A")).isZero();
    }

    @Test
    void tickReleasesLeaseAfterUnexpectedFailure() {
        paidDay();
        doThrow(new IllegalStateException("판정 실패")).when(hooks).beforeChainDayPlan(any());

        assertThatThrownBy(this::tick).hasMessage("판정 실패");

        assertThat(scheduleStateRow().get("lease_owner")).isNull();
        assertThat(scheduleStateRow().get("lease_until")).isNull();
        healHooks();
        DailyChainWorker.TickResult result = worker.runOnce("other-owner");
        assertThat(result.leased()).isTrue();
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }

    @Test
    void dayWithLedgerOnOnlyOneProviderStillReconcilesAndFinishes() {
        payB("");
        takeLedger();
        nextDay();

        tick();

        assertThat(scheduled(DAY)).containsExactlyElementsOf(wholeDay());
        assertThat(itemProviders(run(DAY, 1).id())).containsExactly("B");
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);

        nextDay();
        tick();

        assertThat(scheduled(NEXT_DAY)).contains("RECONCILE *").doesNotContain("CLOSE_SETTLEMENT *");
        assertThat(day(NEXT_DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
        assertThat(runs.findAll()).hasSize(1);
    }

    @Test
    void detailDropsWhatExceedsTheColumn() {
        paidDay();
        unreachable("A");
        unreachable("B");
        tick();

        assertThat(day(DAY).lastDetail().length()).isLessThanOrEqualTo(1000);
        assertThat(ChainDetail.truncate("가".repeat(1_001))).isEqualTo("가".repeat(1_000));
    }

    // ---- 도우미 ----

    /** Mock의 지급 예정을 받으면 그날이 닫히므로 빈 파일을 손으로 만든다. */
    private void uploadEmptyPayoutsOfB() {
        byte[] content = ("HEADER,PAYOUTS,B," + DAY + ",FINAL\n"
                + "payoutGroupId,merchantId,expectedDate,netAmount,feeAmount,currency,status\nTRAILER,0,0\n")
                .getBytes(StandardCharsets.UTF_8);
        importJob.upload(SourceType.PAYOUTS, "B", DAY, content, "ops", "테스트");
    }

    private void assertClosedDayWithRevision(LocalDate date, int revisions) {
        assertThat(day(date).status()).isEqualTo(ScheduleDayStatus.DONE);
        assertThat(run(date, revisions).status()).isEqualTo(SettlementRunStatus.CLOSED);
    }

    private void paymentsAgain() {
        jdbcTemplate.update("DELETE FROM point_restore_lot");
        jdbcTemplate.update("DELETE FROM point_reservation_lot");
        // 취소 건은 멱등 행·원장보다 뒤, 시도보다 앞에 지운다
        for (String table : List.of("recovery_task", "payment_entry", "idempotency_request", "payment_cancel_item",
                "payment_cancel", "payment_attempt", "payment_leg", "orders", "payment")) {
            jdbcTemplate.update("DELETE FROM " + table);
        }
        testTime.set(TestTime.BASE_TIME);
        paidDay();
    }

    /** CH-1과 같은 최종 상태. */
    private void assertSameAsSingleTick() {
        assertThat(jdbcTemplate.queryForList(
                "SELECT status FROM acquisition_request ORDER BY status", String.class))
                .containsExactly("ACCEPTED", "ACCEPTED", "ACCEPTED", "NETTED", "NETTED");
        assertThat(count("SELECT COUNT(*) FROM acquisition_record")).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM reconciliation_issue WHERE status = 'OPEN'")).isZero();
        assertThat(runs.findAll()).extracting(SettlementRun::status).containsExactly(SettlementRunStatus.CLOSED);
        assertThat(run(DAY, 1).snapshotHash()).isEqualTo(expectedHash());
        assertThat(count("SELECT COUNT(*) FROM settlement_item")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM settlement_schedule_day")).isEqualTo(1);
        assertThat(day(DAY).status()).isEqualTo(ScheduleDayStatus.DONE);
    }
}
