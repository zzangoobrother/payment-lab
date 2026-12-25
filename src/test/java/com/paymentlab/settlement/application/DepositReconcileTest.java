package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.PayoutGroupFactsReader;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestRoutePolicies;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 입금 대사(4b 설계 5.7)를 실제 결제·청구 전송·Mock 파일로 검증한다. 결제는 결제사 A로 가고 금액은 80,000원이라
 * 그룹 하나의 수수료는 1,200원, 순액은 78,800원이며 지급 예정일은 D+2다.
 */
class DepositReconcileTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);
    private static final long FEE = 1_200;
    private static final long NET = AMOUNT - FEE;
    private static final String BANK = "BANK-001";

    /** 매입 결과 파일의 컬럼 위치. */
    private static final int REQUEST_ID = 1;
    private static final int KIND = 2;
    private static final int ORIGINAL = 3;
    private static final int AMOUNT_COLUMN = 4;
    /** 머리행의 영업일과 최종본 표시 위치. */
    private static final int HEADER_DATE = 3;
    private static final int HEADER_COMPLETENESS = 4;
    /** 지급 예정 파일의 컬럼 위치. */
    private static final int NET_COLUMN = 3;
    private static final int FEE_COLUMN = 4;

    @Autowired
    ReconcileJob job;
    @Autowired
    ImportSourceFileJob importJob;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    DepositReconciler depositReconciler;
    @Autowired
    PayoutGroupFactsReader reader;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    IssueCloseService closeService;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    SettlementGateway settlementGateway;

    private int bankSequence;

    private JobRunSummary reconcile(LocalDate businessDate) {
        return job.run(businessDate, "ops", "테스트");
    }

    private void submit(LocalDate businessDate) {
        submitJob.run(businessDate, "A", "ops", "테스트");
    }

    private void nextDay() {
        testTime.advance(Duration.ofDays(1));
    }

    private void upload(SourceType type, String source, LocalDate date, byte[] content) {
        importJob.upload(type, source, date, content, "ops", "테스트");
    }

    /** 지급 예정 파일을 받으면 Mock의 그 영업일이 닫힌다. 그 뒤의 매입 결과 파일은 FINAL이다. */
    private byte[] payoutFile(LocalDate date) {
        return mockGateway.settlementFile("payouts", date);
    }

    private byte[] acquisitionFile(LocalDate date) {
        return mockGateway.settlementFile("acquisitions", date);
    }

    private void uploadPayouts(LocalDate date, byte[] content) {
        upload(SourceType.PAYOUTS, "A", date, content);
    }

    private void uploadAcquisitions(LocalDate date, byte[] content) {
        upload(SourceType.ACQUISITIONS, "A", date, content);
    }

    /** 은행 거래 ID를 새로 붙인 한 줄짜리 입금 파일을 오늘 날짜로 적재한다. */
    private void deposit(LocalDate today, String payoutRef, long amount) {
        upload(SourceType.DEPOSITS, BANK, today,
                DepositFile.of(BANK, today).row("BT-" + ++bankSequence, payoutRef, amount).build());
    }

    private long entryId(long paymentId) {
        return count("SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id"
                + " WHERE l.payment_id = ? AND e.action = 'AUTHORIZE'", paymentId);
    }

    /** 결제하고 D에 청구한 뒤 D+1로 옮긴다. */
    private long[] paidAndSubmitted(int payments) {
        long[] entries = new long[payments];
        for (int i = 0; i < payments; i++) {
            entries[i] = entryId(paidPayment("O-" + (i + 1)));
        }
        submit(DAY);
        nextDay();
        return entries;
    }

    /** 지급 예정 파일의 첫 행에 있는 그룹 ID. */
    private static String groupIdOf(byte[] payoutFile) {
        return lines(payoutFile).get(2).getFirst();
    }

    private static List<List<String>> lines(byte[] file) {
        return new String(file, StandardCharsets.UTF_8).lines().map(line -> List.of(line.split(",", -1))).toList();
    }

    private static List<String> rowOf(byte[] acquisitionFile, long entryId) {
        return lines(acquisitionFile).stream()
                .filter(fields -> fields.size() > REQUEST_ID && fields.get(REQUEST_ID).equals("ACQ-" + entryId))
                .findFirst().orElseThrow();
    }

    private static Predicate<List<String>> rowFor(long entryId) {
        return row -> row.get(REQUEST_ID).equals("ACQ-" + entryId);
    }

    private static UnaryOperator<List<String>> set(int column, String value) {
        return row -> {
            List<String> copy = new ArrayList<>(row);
            copy.set(column, value);
            return copy;
        };
    }

    private static UnaryOperator<List<String>> both(UnaryOperator<List<String>> first,
            UnaryOperator<List<String>> second) {
        return row -> second.apply(first.apply(row));
    }

    private static PayoutGroupKey key(String groupId) {
        return new PayoutGroupKey("A", groupId);
    }

    private static String groupRef(String groupId) {
        return SourceRef.of("PAYOUT", "A", groupId);
    }

    private PayoutGroupDetail detail(String groupId) {
        return reader.detail(key(groupId), LocalDate.ofInstant(testTime.now(), ZoneId.of("Asia/Seoul")))
                .orElseThrow();
    }

    private List<ReconciliationIssue> depositStageIssues() {
        return issues.findAll().stream().filter(issue -> issue.stage() == IssueStage.DEPOSIT).toList();
    }

    private List<ReconciliationIssue> unresolved(String sourceRef) {
        return issues.findAll().stream()
                .filter(issue -> issue.sourceRef().equals(sourceRef) && issue.status().isUnresolved())
                .toList();
    }

    private ReconciliationIssue issue(String sourceRef, IssueType type) {
        return issues.findByStageAndSourceRefAndIssueType(IssueStage.DEPOSIT, sourceRef, type).orElseThrow();
    }

    private boolean hasIssue(String sourceRef, IssueType type) {
        return issues.findByStageAndSourceRefAndIssueType(IssueStage.DEPOSIT, sourceRef, type).isPresent();
    }

    private void assertUnresolved(String sourceRef, Tuple... expected) {
        assertThat(unresolved(sourceRef))
                .extracting(ReconciliationIssue::issueType, ReconciliationIssue::status)
                .containsExactlyInAnyOrder(expected);
    }

    private static Tuple open(IssueType type) {
        return tuple(type, IssueStatus.OPEN);
    }

    private static Tuple waiting(IssueType type) {
        return tuple(type, IssueStatus.WAITING);
    }

    private void assertGross(String groupId, long expected, long actual) {
        assertThat(issue(groupRef(groupId), IssueType.PAYOUT_GROSS_MISMATCH)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.expectedAmount()).isEqualTo(expected);
            assertThat(issue.actualAmount()).isEqualTo(actual);
        });
    }

    private void assertLedgerUnchanged(LedgerSnapshot before) {
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    @SuppressWarnings("unchecked")
    void groupKnownOnlyFromAcquisitionsIsPayoutMissing() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        String fileRef = SourceRef.of("FILE", "PAYOUTS", "A", DAY);

        JobRunSummary summary = reconcile(DAY);

        assertThat(summary.counts()).containsEntry("payoutGroups", 1L).containsEntry("deposits", 0L);
        assertUnresolved(groupRef(groupId), waiting(IssueType.PAYOUT_MISSING));
        assertUnresolved(fileRef, waiting(IssueType.SOURCE_FILE_MISSING));
        assertThat(issue(groupRef(groupId), IssueType.PAYOUT_MISSING)).satisfies(issue -> {
            assertThat(issue.provider()).isEqualTo("A");
            assertThat(issue.paymentId()).isNull();
            assertThat(issue.businessDate()).isEqualTo(DAY);
        });

        nextDay();
        reconcile(DAY);
        assertUnresolved(groupRef(groupId), open(IssueType.PAYOUT_MISSING));
        assertUnresolved(fileRef, open(IssueType.SOURCE_FILE_MISSING));

        uploadPayouts(DAY, payouts);
        reconcile(DAY);
        ReconciliationIssue resolved = issue(groupRef(groupId), IssueType.PAYOUT_MISSING);
        assertThat(resolved.status()).isEqualTo(IssueStatus.RESOLVED);
        assertThat(resolved.resolutionRef()).startsWith("PAYOUT_ID:");
        assertUnresolved(fileRef);
        // D+2는 지급 예정일이다
        assertUnresolved(groupRef(groupId), waiting(IssueType.NOT_DEPOSITED));
        assertLedgerUnchanged(before);

        // 그룹 행이 빠진 지급 예정 파일이면 파일은 도착했으므로 바로 OPEN이다
        LocalDate later = DAY.plusDays(2);
        paidPayment("O-LATER");
        submit(later);
        nextDay();
        byte[] omitted = CsvTamper.of(payoutFile(later)).removeRow(row -> true).build();
        uploadPayouts(later, omitted);
        uploadAcquisitions(later, acquisitionFile(later));
        String laterGroup = jdbcTemplate.queryForObject(
                "SELECT payout_group_id FROM acquisition_record WHERE business_date = ?", String.class, later);
        reconcile(later);

        assertUnresolved(groupRef(laterGroup), open(IssueType.PAYOUT_MISSING));
    }

    @Test
    void emptyFinalFileReevaluatesGroupThroughOpenWaitingIssue() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        deposit(NEXT_DAY, "A:" + groupId, NET);

        reconcile(DAY);

        assertUnresolved(groupRef(groupId), waiting(IssueType.PAYOUT_UNVERIFIED));
        assertThat(depositStageIssues()).noneMatch(issue -> issue.sourceRef().startsWith("DEPOSIT:"));

        uploadAcquisitions(DAY, CsvTamper.of(acquisitionFile(DAY)).removeRow(row -> true).build());
        reconcile(DAY);

        assertUnresolved(groupRef(groupId), open(IssueType.PAYOUT_GROSS_MISMATCH));
        assertThat(issue(groupRef(groupId), IssueType.PAYOUT_UNVERIFIED).status()).isEqualTo(IssueStatus.RESOLVED);
        assertGross(groupId, 0, AMOUNT);
    }

    @Test
    void requestStatusChangeReevaluatesGroupWithoutNewSource() {
        long paymentId = paidPayment("O-1");
        long entryId = entryId(paymentId);
        LocalDate yesterday = DAY.minusDays(1);
        // 같은 요청 ID·원승인이고 요청 영업일만 다른 접수. 앱의 청구는 409 응답을 잃는다
        assertThat(mockGateway.submitAcquisition("ACQ-" + entryId, "PURCHASE", authorizationExtTxId(paymentId),
                null, AMOUNT, "M001", yesterday)).isEqualTo(200);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new AcquisitionSubmitResult.Unknown("COMMUNICATION_ERROR");
        }).when(settlementGateway).submit(any(AcquisitionSubmission.class));
        submit(DAY);
        reset(settlementGateway);
        nextDay();
        byte[] payouts = payoutFile(yesterday);
        String groupId = groupIdOf(payouts);
        uploadPayouts(yesterday, payouts);
        uploadAcquisitions(yesterday, acquisitionFile(yesterday));
        deposit(NEXT_DAY, "A:" + groupId, NET);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        reconcile(DAY);

        assertThat(detail(groupId).facts().ourNet()).isEqualTo(AMOUNT);
        assertUnresolved(groupRef(groupId));

        nextDay();
        submit(NEXT_DAY);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM acquisition_request", String.class))
                .isEqualTo("REJECTED");
        // D의 원장이 아니라 바뀐 청구로만 원장이 들어오는 영업일이다
        JobRunSummary summary = reconcile(NEXT_DAY);

        assertThat(summary.counts()).containsEntry("files", 0L).containsEntry("payoutGroups", 1L);
        assertGross(groupId, 0, AMOUNT);
        assertThat(detail(groupId).members()).extracting(Member::counted, Member::exclusion)
                .containsExactly(tuple(false, AcquisitionRules.Exclusion.REQUEST_SETTLED));
        assertThat(issues.findByStageAndSourceRefAndIssueType(IssueStage.ACQUISITION,
                SourceRef.of("ENTRY", entryId), IssueType.UNEXPECTED_ACQUISITION).orElseThrow().status())
                .isEqualTo(IssueStatus.OPEN);
        assertLedgerUnchanged(before);
    }

    @Test
    void foreignOriginalResultIsExcludedFromOurNet() {
        long paymentA = paidPayment("O-A");
        long paymentB = paidPayment("O-B");
        long entryId = entryId(paymentA);
        assertThat(mockGateway.submitAcquisition("ACQ-" + entryId, "PURCHASE", authorizationExtTxId(paymentB), null,
                AMOUNT, "M001", DAY)).isEqualTo(200);
        doAnswer(invocation -> {
            AcquisitionSubmission submission = invocation.getArgument(0);
            Object result = invocation.callRealMethod();
            return submission.requestId().equals("ACQ-" + entryId)
                    ? new AcquisitionSubmitResult.Unknown("COMMUNICATION_ERROR")
                    : result;
        }).when(settlementGateway).submit(any());
        submit(DAY);
        reset(settlementGateway);
        nextDay();
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));

        reconcile(DAY);

        assertGross(groupId, 0, AMOUNT);
        assertThat(detail(groupId).members()).singleElement().satisfies(member -> {
            assertThat(member.entryId()).isEqualTo(entryId);
            assertThat(member.paymentId()).isEqualTo(paymentA);
            assertThat(member.counted()).isFalse();
            assertThat(member.exclusion()).isEqualTo(AcquisitionRules.Exclusion.ORIGINAL_MISMATCH);
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void laterFinalWithExtraRowReevaluatesItsGroup() {
        long first = entryId(paidPayment("O-1"));
        long second = entryId(paidPayment("O-2"));
        // 둘째는 접수됐지만 매입되지 않아 지급 예정에도 첫 파일에도 없다
        mockGateway.armAcquisitionFault("ACQ-" + second, "DROP", 0);
        submit(DAY);
        nextDay();
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        byte[] file = acquisitionFile(DAY);
        uploadAcquisitions(DAY, file);
        reconcile(DAY);
        assertUnresolved(groupRef(groupId), waiting(IssueType.NOT_DEPOSITED));

        List<String> extra = set(REQUEST_ID, "ACQ-" + second).andThen(set(0, "A-ACQ-EXTRA"))
                .andThen(set(ORIGINAL, originalOf(second))).apply(rowOf(file, first));
        uploadAcquisitions(DAY, CsvTamper.of(file).addRow(extra).build());
        reconcile(DAY);

        assertGross(groupId, 2 * AMOUNT, AMOUNT);
    }

    private String originalOf(long entryId) {
        return jdbcTemplate.queryForObject("SELECT a.ext_tx_id FROM payment_entry e"
                + " JOIN payment_attempt a ON a.id = e.attempt_id WHERE e.id = ?", String.class, entryId);
    }

    @Test
    void rowMissingFromFinalStillCountsInOurNet() {
        long[] entries = paidAndSubmitted(2);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        byte[] file = acquisitionFile(DAY);
        uploadAcquisitions(DAY, CsvTamper.of(file).header(set(HEADER_COMPLETENESS, "PARTIAL")).build());
        uploadAcquisitions(DAY, CsvTamper.of(file).removeRow(rowFor(entries[1])).build());

        reconcile(DAY);

        assertThat(detail(groupId).facts().ourNet()).isEqualTo(2 * AMOUNT);
        assertThat(hasIssue(groupRef(groupId), IssueType.PAYOUT_GROSS_MISMATCH)).isFalse();
        assertThat(hasIssue(groupRef(groupId), IssueType.FEE_MISMATCH)).isFalse();
    }

    @Test
    void duplicateAndAmountTamperedResultsDoNotMoveOurNet() {
        long[] entries = paidAndSubmitted(2);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        byte[] file = acquisitionFile(DAY);
        uploadAcquisitions(DAY, CsvTamper.of(file)
                .replace(rowFor(entries[1]), set(AMOUNT_COLUMN, "90000"))
                .addRow(set(0, "A-ACQ-DUPLICATE").apply(rowOf(file, entries[0])))
                .build());

        reconcile(DAY);

        assertThat(issues.findAll()).extracting(ReconciliationIssue::issueType)
                .contains(IssueType.DUPLICATE_ACQUISITION, IssueType.ACQUISITION_AMOUNT_MISMATCH)
                .doesNotContain(IssueType.PAYOUT_GROSS_MISMATCH, IssueType.FEE_MISMATCH);
        assertThat(detail(groupId).facts().ourNet()).isEqualTo(2 * AMOUNT);
        assertThat(detail(groupId).members()).extracting(Member::exclusion)
                .containsExactlyInAnyOrder(null, null, AcquisitionRules.Exclusion.NOT_FIRST);
    }

    @Test
    void kindOrOriginalTamperedResultLeavesOurNet() {
        long[] entries = paidAndSubmitted(2);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        uploadAcquisitions(DAY, CsvTamper.of(acquisitionFile(DAY))
                .replace(rowFor(entries[0]), set(KIND, "REFUND"))
                .replace(rowFor(entries[1]), set(ORIGINAL, "EXT-OTHER"))
                .build());

        reconcile(DAY);

        assertGross(groupId, 0, 2 * AMOUNT);
        assertThat(detail(groupId).members()).extracting(Member::entryId, Member::exclusion)
                .containsExactlyInAnyOrder(tuple(entries[0], AcquisitionRules.Exclusion.KIND_MISMATCH),
                        tuple(entries[1], AcquisitionRules.Exclusion.ORIGINAL_MISMATCH));
    }

    @Test
    void unrequestedAcquisitionInGroupIsGrossMismatch() {
        paidPayment("O-1");
        submit(DAY);
        long unrequested = paidPayment("O-2");
        assertThat(mockGateway.submitAcquisition("DIRECT-1", "PURCHASE", authorizationExtTxId(unrequested), null,
                AMOUNT, "M001", DAY)).isEqualTo(200);
        nextDay();
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));

        reconcile(DAY);

        assertThat(issues.findAll()).extracting(ReconciliationIssue::issueType)
                .contains(IssueType.UNEXPECTED_ACQUISITION);
        assertGross(groupId, AMOUNT, 2 * AMOUNT);
        assertThat(detail(groupId).members())
                .filteredOn(member -> member.requestId().equals("DIRECT-1")).singleElement().satisfies(member -> {
                    assertThat(member.entryId()).isNull();
                    assertThat(member.paymentId()).isNull();
                    assertThat(member.requestAmount()).isNull();
                    assertThat(member.exclusion()).isEqualTo(AcquisitionRules.Exclusion.NO_REQUEST);
                });
    }

    @Test
    void unmatchedDepositResolvesWhenPayoutArrives() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));
        deposit(NEXT_DAY, "A:" + groupId, NET);
        String depositRef = SourceRef.of("DEPOSIT", BANK, "BT-1");

        JobRunSummary summary = reconcile(DAY);

        assertThat(summary.counts()).containsEntry("deposits", 1L);
        assertThat(issue(depositRef, IssueType.UNMATCHED_DEPOSIT)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.provider()).isNull();
            assertThat(issue.paymentId()).isNull();
            assertThat(issue.expectedAmount()).isNull();
            assertThat(issue.actualAmount()).isEqualTo(NET);
        });

        uploadPayouts(DAY, payouts);
        reconcile(DAY);

        ReconciliationIssue resolved = issue(depositRef, IssueType.UNMATCHED_DEPOSIT);
        assertThat(resolved.status()).isEqualTo(IssueStatus.RESOLVED);
        assertThat(resolved.resolutionRef())
                .isEqualTo(SourceRef.of("PAYOUT_ID", count("SELECT id FROM payout_record")));
        assertThat(detail(groupId).facts().depositSum()).isEqualTo(NET);
        assertThat(hasIssue(groupRef(groupId), IssueType.NOT_DEPOSITED)).isFalse();
        assertUnresolved(groupRef(groupId));
    }

    @Test
    void malformedPayoutRefIsUnmatchedNotFailure() {
        // 마지막은 컬럼 길이 경계(255자)다
        List<String> refs = List.of("garbage", "A:NO-SUCH-GROUP", "A:%zz", "a:b:c", "X".repeat(200) + ":G",
                "A:" + "x".repeat(253));
        DepositFile file = DepositFile.of(BANK, DAY);
        for (int i = 0; i < refs.size(); i++) {
            file.row("BT-" + i, refs.get(i), 100);
        }
        upload(SourceType.DEPOSITS, BANK, DAY, file.build());

        JobRunSummary summary = reconcile(DAY);

        assertThat(summary.counts()).containsEntry("deposits", (long) refs.size());
        assertThat(depositStageIssues())
                .filteredOn(issue -> issue.issueType() != IssueType.SOURCE_FILE_MISSING)
                .hasSize(refs.size()).allSatisfy(issue -> {
                    assertThat(issue.issueType()).isEqualTo(IssueType.UNMATCHED_DEPOSIT);
                    assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
                });
    }

    /** 지급 예정·최종본·전액 입금을 적재하고 대사해 그룹에 미해결 이슈가 없는 상태를 만든다. */
    private String cleanGroup() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));
        deposit(NEXT_DAY, "A:" + groupId, NET);
        reconcile(DAY);
        assertUnresolved(groupRef(groupId));
        return groupId;
    }

    @Test
    void extraDepositAfterCleanReconcileIsDepositOver() {
        String groupId = cleanGroup();
        nextDay();
        deposit(DAY.plusDays(2), "A:" + groupId, 100);

        reconcile(NEXT_DAY);

        assertUnresolved(groupRef(groupId), open(IssueType.DEPOSIT_OVER));
        assertThat(issue(groupRef(groupId), IssueType.DEPOSIT_OVER)).satisfies(issue -> {
            assertThat(issue.expectedAmount()).isEqualTo(NET);
            assertThat(issue.actualAmount()).isEqualTo(NET + 100);
        });
    }

    @Test
    void splitDepositsResolveShortage() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));
        deposit(NEXT_DAY, "A:" + groupId, 30_000);

        reconcile(DAY);

        assertUnresolved(groupRef(groupId), waiting(IssueType.DEPOSIT_SHORT));

        deposit(NEXT_DAY, "A:" + groupId, NET - 30_000);
        reconcile(DAY);

        assertUnresolved(groupRef(groupId));
        assertThat(issue(groupRef(groupId), IssueType.DEPOSIT_SHORT).status()).isEqualTo(IssueStatus.RESOLVED);
    }

    @Test
    void ourNetIsExactTotalRegardlessOfMemberOrder() {
        long[] entries = paidAndSubmitted(3);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, CsvTamper.of(payouts)
                .replace(row -> true, both(set(NET_COLUMN, Long.toString(Long.MAX_VALUE - FEE)),
                        set(FEE_COLUMN, Long.toString(FEE))))
                .build());
        // 순서대로 더하면 둘째에서 넘치고 셋째를 빼야 범위에 들어온다
        byte[] file = acquisitionFile(DAY);
        CsvTamper ordered = CsvTamper.of(file).removeRow(row -> true);
        ordered.addRow(rowOf(file, entries[0])).addRow(rowOf(file, entries[1]))
                .addRow(set(KIND, "REFUND").apply(rowOf(file, entries[2])));
        uploadAcquisitions(DAY, ordered.build());
        setRequest(entries[0], Long.MAX_VALUE, "PURCHASE");
        setRequest(entries[1], 1, "PURCHASE");
        setRequest(entries[2], 1, "REFUND");

        reconcile(DAY);

        assertThat(detail(groupId).facts().ourNet()).isEqualTo(Long.MAX_VALUE);
        assertThat(hasIssue(groupRef(groupId), IssueType.PAYOUT_GROSS_MISMATCH)).isFalse();
    }

    private void setRequest(long entryId, long amount, String kind) {
        assertThat(jdbcTemplate.update(
                "UPDATE acquisition_request SET amount = ?, kind = ? WHERE payment_entry_id = ?", amount, kind,
                entryId)).isEqualTo(1);
    }

    @Test
    void missingFeeRuleRaisesFeeMismatch() {
        jdbcTemplate.update("DELETE FROM settlement_fee_rule WHERE version = '1' AND provider = 'B'");
        routePolicies.activate("test-b-only", List.of(TestRoutePolicies.Rule.of("*", "*", "B")));
        paidPayment("O-1");
        submitJob.run(DAY, "B", "ops", "테스트");
        nextDay();
        byte[] payouts = mockGatewayB.settlementFile("payouts", DAY);
        String groupId = groupIdOf(payouts);
        upload(SourceType.PAYOUTS, "B", DAY, payouts);
        upload(SourceType.ACQUISITIONS, "B", DAY, mockGatewayB.settlementFile("acquisitions", DAY));

        reconcile(DAY);

        ReconciliationIssue mismatch = issue(SourceRef.of("PAYOUT", "B", groupId), IssueType.FEE_MISMATCH);
        assertThat(mismatch.status()).isEqualTo(IssueStatus.OPEN);
        assertThat(mismatch.detail()).isEqualTo("NO_FEE_RULE");
        assertThat(mismatch.expectedAmount()).isNull();
        assertThat(mismatch.actualAmount()).isEqualTo(FEE);
        assertThat(mismatch.provider()).isEqualTo("B");
    }

    @Test
    void noApplicablePolicyRaisesFeeMismatchNotFailure() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));
        jdbcTemplate.update("UPDATE settlement_policy_version SET effective_from = '9999-12-31'");

        reconcile(DAY);

        assertThat(issue(groupRef(groupId), IssueType.FEE_MISMATCH)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.detail()).isEqualTo("NO_FEE_RULE");
        });
    }

    @Test
    void feeIsJudgedWithVersionApplicableOnAcquisitionDate() {
        String groupId = cleanGroup();
        // 매입 영업일 뒤에 시작하는 버전은 이 그룹에 적용하지 않는다
        feePolicies.register("2", NEXT_DAY, Map.of("A", "0.020000"));

        reconcile(DAY);

        assertThat(hasIssue(groupRef(groupId), IssueType.FEE_MISMATCH)).isFalse();

        feePolicies.register("3", DAY, Map.of("A", "0.020000"));

        reconcile(DAY);

        assertThat(issue(groupRef(groupId), IssueType.FEE_MISMATCH)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.expectedAmount()).isEqualTo(1_600);
            assertThat(issue.actualAmount()).isEqualTo(FEE);
            assertThat(issue.detail()).isEqualTo("policyVersion=3;feeRate=0.020000");
        });
    }

    @Test
    void laterDateResultPointingToSameGroupReopensUnverified() {
        long entryId = paidAndSubmitted(1)[0];
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, CsvTamper.of(payouts).replace(row -> true, set(NET_COLUMN, "70000")).build());
        reconcile(DAY);
        byte[] file = acquisitionFile(DAY);
        uploadAcquisitions(DAY, file);
        reconcile(DAY);
        ReconciliationIssue unverified = issue(groupRef(groupId), IssueType.PAYOUT_UNVERIFIED);
        assertThat(unverified.status()).isEqualTo(IssueStatus.RESOLVED);
        ReconciliationIssue gross = issue(groupRef(groupId), IssueType.PAYOUT_GROSS_MISMATCH);

        nextDay();
        // 다른 영업일의 결과가 같은 그룹을 가리킨다. 그 영업일의 최종본은 없다
        List<String> later = set(0, "A-ACQ-LATER").andThen(set(8, NEXT_DAY.toString())).apply(rowOf(file, entryId));
        uploadAcquisitions(NEXT_DAY, CsvTamper.of(file)
                .header(both(set(HEADER_DATE, NEXT_DAY.toString()), set(HEADER_COMPLETENESS, "PARTIAL")))
                .removeRow(row -> true).addRow(later).build());
        reconcile(NEXT_DAY);

        assertThat(issue(groupRef(groupId), IssueType.PAYOUT_UNVERIFIED)).satisfies(issue -> {
            assertThat(issue.id()).isEqualTo(unverified.id());
            // 기한은 가장 이른 매입 영업일부터 재므로 이미 지났다
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
        });
        assertThat(issue(groupRef(groupId), IssueType.PAYOUT_GROSS_MISMATCH)).satisfies(issue -> {
            assertThat(issue.status()).isEqualTo(IssueStatus.OPEN);
            assertThat(issue.lastSeenAt()).isEqualTo(gross.lastSeenAt());
        });
    }

    @Test
    void policyOfPayoutBusinessDateIsUsedWhenAcquisitionDateIsEarlier() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        byte[] file = acquisitionFile(DAY);
        uploadAcquisitions(DAY, file);
        // 같은 그룹의 지급 예정이 다음 영업일로 적재되고, 그날부터 정책 버전 2가 적용된다
        upload(SourceType.PAYOUTS, "A", NEXT_DAY,
                CsvTamper.of(payouts).header(set(HEADER_DATE, NEXT_DAY.toString())).build());
        feePolicies.register("2", NEXT_DAY, Map.of("A", "0.020000"));

        PayoutGroupDetail detail = detail(groupId);

        assertThat(detail.acquisitionDates()).containsExactly(DAY, NEXT_DAY);
        assertThat(detail.facts().policyVersion()).isEqualTo("2");
        assertThat(detail.facts().feeRate()).isEqualTo(new BigDecimal("0.020000"));
    }

    @Test
    void repeatedReconcileKeepsRowsAndFirstSeen() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        uploadPayouts(DAY, payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));
        deposit(NEXT_DAY, "garbage", 100);
        Instant first = testTime.now();
        reconcile(DAY);
        List<ReconciliationIssue> before = depositStageIssues().stream()
                .filter(issue -> issue.status().isUnresolved()
                        && issue.issueType() != IssueType.SOURCE_FILE_MISSING)
                .toList();
        assertThat(before).extracting(ReconciliationIssue::issueType)
                .containsExactlyInAnyOrder(IssueType.NOT_DEPOSITED, IssueType.UNMATCHED_DEPOSIT);
        testTime.advance(Duration.ofHours(1));

        reconcile(DAY);

        for (ReconciliationIssue earlier : before) {
            assertThat(issue(earlier.sourceRef(), earlier.issueType())).satisfies(issue -> {
                assertThat(issue.id()).isEqualTo(earlier.id());
                assertThat(issue.status()).isEqualTo(earlier.status());
                assertThat(issue.firstSeenAt()).isEqualTo(first);
                assertThat(issue.lastSeenAt()).isEqualTo(first.plus(Duration.ofHours(1)));
            });
        }
    }

    @Test
    void lostRunWritesNothing() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        deposit(NEXT_DAY, "garbage", 100);
        long depositId = count("SELECT id FROM deposit_record");
        // 중단 처리돼 소유를 잃은 실행
        RunContext lost = new RunContext(-1, new JobRequest(JobType.RECONCILE, DAY, "*", "ops", "테스트"),
                new RunCounters());
        ReconcileScope scope = new ReconcileScope(DAY, NEXT_DAY, testTime.now(), lost);

        for (ReconcileTargets targets : List.of(targets(Set.of(key(groupId)), Set.of()),
                targets(Set.of(), Set.of(depositId)))) {
            assertThatThrownBy(() -> depositReconciler.reconcile(targets, scope))
                    .isInstanceOf(RunLostException.class);
        }
        assertThat(issues.count()).isZero();
    }

    private static ReconcileTargets targets(Set<PayoutGroupKey> groups, Set<Long> depositIds) {
        return new ReconcileTargets(Set.of(), Set.of(), Set.of(), groups, depositIds, List.of());
    }

    @Test
    void recordsOfLoadingFilesAreNotUsed() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));
        // 첫 청크를 커밋한 뒤 중단돼 LOADING으로 남는 지급 예정·입금 파일
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> uploadPayouts(DAY, payouts)).hasMessage("중단");
        assertThatThrownBy(() -> deposit(NEXT_DAY, "A:" + groupId, NET)).hasMessage("중단");
        reset(hooks);
        assertThat(count("SELECT COUNT(*) FROM payout_record")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM deposit_record")).isEqualTo(1);

        JobRunSummary summary = reconcile(DAY);

        assertThat(summary.counts()).containsEntry("deposits", 0L);
        assertThat(detail(groupId)).satisfies(detail -> {
            assertThat(detail.payout()).isNull();
            assertThat(detail.deposits()).isEmpty();
            assertThat(detail.facts().depositSum()).isZero();
            assertThat(detail.facts().payoutFilesLoaded()).isFalse();
        });
        assertUnresolved(groupRef(groupId), waiting(IssueType.PAYOUT_MISSING));

        // 지급 예정만 끝까지 적재해도 LOADING 입금은 입금 합계에 들어가지 않는다
        uploadPayouts(DAY, payouts);
        reconcile(DAY);

        assertUnresolved(groupRef(groupId), waiting(IssueType.NOT_DEPOSITED));
        assertThat(issue(groupRef(groupId), IssueType.NOT_DEPOSITED).actualAmount()).isZero();
    }

    @Test
    void groupIsUnverifiedWhileFinalAcquisitionFileIsLoading() {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        // 첫 청크를 커밋한 뒤 중단돼 LOADING으로 남는 FINAL 매입 결과 파일
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> uploadAcquisitions(DAY, acquisitionFile(DAY))).hasMessage("중단");
        reset(hooks);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT CONCAT(status, ':', completeness) FROM import_file WHERE source_type = 'ACQUISITIONS'",
                String.class)).isEqualTo("LOADING:FINAL");

        reconcile(DAY);

        assertUnresolved(groupRef(groupId),
                waiting(IssueType.PAYOUT_UNVERIFIED), waiting(IssueType.NOT_DEPOSITED));
        assertThat(hasIssue(groupRef(groupId), IssueType.PAYOUT_GROSS_MISMATCH)).isFalse();
    }

    /**
     * 알려진 한계를 고정한다. V10 이전에 적재한 매입 결과는 원승인 ID와 지급 그룹 ID가 비어 있고, 새 형식의 파일을
     * 다시 받아도 채워지지 않는다.
     */
    @Test
    void recordsLoadedBeforeV10ConflictAndLeaveGroupUnmatched() {
        paidAndSubmitted(2);
        uploadAcquisitions(DAY, acquisitionFile(DAY));
        jdbcTemplate.update("UPDATE acquisition_record SET original_ext_tx_id = NULL, payout_group_id = NULL");
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        uploadPayouts(DAY, payouts);
        uploadAcquisitions(DAY, acquisitionFile(DAY));

        reconcile(DAY);

        assertThat(jdbcTemplate.queryForList(
                "SELECT status FROM import_file WHERE source_type = 'ACQUISITIONS'", String.class))
                .containsExactly("LOADED", "LOADED");
        assertThat(count("SELECT COUNT(*) FROM acquisition_record WHERE payout_group_id IS NULL")).isEqualTo(2);
        // 거래 내역 파일을 적재하지 않아 생기는 승인 단계·파일 도착 이슈는 이 테스트의 관심 밖이다
        assertThat(issues.findAll()).filteredOn(issue -> issue.status().isUnresolved()
                        && issue.stage() != IssueStage.AUTHORIZATION
                        && issue.issueType() != IssueType.SOURCE_FILE_MISSING)
                .extracting(ReconciliationIssue::stage, ReconciliationIssue::issueType,
                        ReconciliationIssue::status, ReconciliationIssue::detail)
                .containsExactlyInAnyOrder(
                        tuple(IssueStage.ACQUISITION, IssueType.SOURCE_CONFLICT, IssueStatus.OPEN,
                                "originalExtTxId, payoutGroupId"),
                        tuple(IssueStage.ACQUISITION, IssueType.SOURCE_CONFLICT, IssueStatus.OPEN,
                                "originalExtTxId, payoutGroupId"),
                        tuple(IssueStage.DEPOSIT, IssueType.PAYOUT_GROSS_MISMATCH, IssueStatus.OPEN, null),
                        tuple(IssueStage.DEPOSIT, IssueType.NOT_DEPOSITED, IssueStatus.WAITING, null));
        assertGross(groupId, 0, 2 * AMOUNT);
    }

    /**
     * C-13. 닫은 대기 이슈만이 그 그룹을 다시 모으는 길이다. closeByOperator가 false면 같은 준비에서 이슈를
     * RESOLVED로 바꿔, 다른 길로는 그룹이 수집되지 않음을 보이는 대조 경우다.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closedPayoutUnverifiedGroupIsReevaluatedWhenFinalArrivesWithoutItsRows(boolean closeByOperator) {
        paidAndSubmitted(1);
        byte[] payouts = payoutFile(DAY);
        String groupId = groupIdOf(payouts);
        long tamperedNet = 70_000;
        uploadPayouts(DAY, CsvTamper.of(payouts).replace(row -> true, set(NET_COLUMN, Long.toString(tamperedNet)))
                .build());
        byte[] file = acquisitionFile(DAY);
        uploadAcquisitions(DAY, CsvTamper.of(file).header(set(HEADER_COMPLETENESS, "PARTIAL")).build());
        deposit(NEXT_DAY, "A:" + groupId, tamperedNet);
        // 매입 영업일 D의 대기 기한(D+1)이 지난다
        nextDay();
        reconcile(DAY);
        assertUnresolved(groupRef(groupId), open(IssueType.PAYOUT_UNVERIFIED));
        ReconciliationIssue unverified = issue(groupRef(groupId), IssueType.PAYOUT_UNVERIFIED);

        if (closeByOperator) {
            closeService.close(unverified.id(), "최종본을 기다리지 않는다", null, "op");
        } else {
            assertThat(jdbcTemplate.update("UPDATE reconciliation_issue SET status = 'RESOLVED' WHERE id = ?",
                    unverified.id())).isEqualTo(1);
        }
        assertUnresolved(groupRef(groupId));
        // 청구의 updated_at이 마지막 성공 대사의 시작보다 앞서 원장으로는 다시 모이지 않는다
        testTime.advance(Duration.ofHours(1));
        uploadAcquisitions(DAY, CsvTamper.of(file).removeRow(row -> true).build());

        reconcile(NEXT_DAY);

        if (closeByOperator) {
            assertGross(groupId, AMOUNT, tamperedNet + FEE);
            assertThat(issue(groupRef(groupId), IssueType.PAYOUT_UNVERIFIED).status()).isEqualTo(IssueStatus.CLOSED);
        } else {
            assertThat(hasIssue(groupRef(groupId), IssueType.PAYOUT_GROSS_MISMATCH)).isFalse();
        }
    }
}
