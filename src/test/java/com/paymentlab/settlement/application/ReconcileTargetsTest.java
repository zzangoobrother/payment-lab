package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.DepositRecord;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.PayoutRecord;
import com.paymentlab.settlement.domain.ProviderTransactionRecord;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordRepository;
import com.paymentlab.settlement.infrastructure.DepositRecordRepository;
import com.paymentlab.settlement.infrastructure.PayoutRecordRepository;
import com.paymentlab.settlement.infrastructure.ProviderTransactionRecordRepository;
import com.paymentlab.settlement.infrastructure.ReconcileTargetReader;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.settlement.infrastructure.SqlBatches;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 대사가 평가할 단위를 모으는 규칙(4a 설계 5.7 평가 대상 1~3, 4b 설계 5.8). */
class ReconcileTargetsTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final Instant TWO_DAYS_AGO = TestTime.BASE_TIME.minus(Duration.ofDays(2));
    private static final Instant LAST_START = TestTime.BASE_TIME.plus(Duration.ofHours(1));

    @Autowired
    ReconcileTargetReader reader;
    @Autowired
    SubmitAcquisitionJob submitJob;
    @Autowired
    CancelService cancelService;
    @Autowired
    ProviderTransactionRecordRepository transactions;
    @Autowired
    AcquisitionRecordRepository acquisitions;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    PayoutRecordRepository payouts;
    @Autowired
    DepositRecordRepository deposits;

    private int fileSequence;

    private long entryId(long paymentId, String action) {
        return count("""
                SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ? AND e.action = ? AND e.attempt_id IS NOT NULL""", paymentId, action);
    }

    private AuthKey keyOf(long entryId) {
        return jdbcTemplate.queryForObject("""
                SELECT e.action, a.provider, a.merchant_request_id
                FROM payment_entry e JOIN payment_attempt a ON a.id = e.attempt_id WHERE e.id = ?""",
                (rs, n) -> new AuthKey(rs.getString("provider"),
                        "AUTHORIZE".equals(rs.getString("action")) ? "AUTH" : "CANCEL",
                        rs.getString("merchant_request_id")), entryId);
    }

    private void setRequest(long entryId, String column, Object value) {
        assertThat(jdbcTemplate.update("UPDATE acquisition_request SET " + column + " = ? WHERE payment_entry_id = ?",
                value, entryId)).isEqualTo(1);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private long insertFile(String status, Instant reconciledAt) {
        String hash = String.format("%064d", ++fileSequence);
        jdbcTemplate.update("""
                INSERT INTO import_file (source_type, source, business_date, content_hash, content, row_count,
                    inserted_count, duplicate_count, conflict_count, status, completeness, imported_by, created_at,
                    reconciled_at)
                VALUES ('TRANSACTIONS', 'A', ?, ?, '', 0, 0, 0, 0, ?, 'FINAL', 'test', ?, ?)""",
                DAY, hash, status, utc(TestTime.BASE_TIME), reconciledAt == null ? null : utc(reconciledAt));
        return count("SELECT id FROM import_file WHERE content_hash = ?", hash);
    }

    private void transaction(long fileId, String provider, String kind, String requestId) {
        transactions.save(new ProviderTransactionRecord(provider, kind, "EXT-" + requestId, requestId,
                "CANCEL".equals(kind) ? "EXT-ORIGINAL" : null, Money.won(AMOUNT), TestTime.BASE_TIME, DAY,
                fileId, 1));
    }

    private long acquisition(long fileId, String provider, String externalId, String requestId) {
        return acquisitions.save(new AcquisitionRecord(provider, externalId, requestId, AcquisitionKind.PURCHASE,
                Money.won(AMOUNT), "ACQUIRED", null, TestTime.BASE_TIME, DAY, false,
                "EXT-ORIGINAL", "G-" + DAY, fileId, 1)).id();
    }

    private void payout(long fileId, String groupId) {
        payouts.save(new PayoutRecord("A", groupId, "M001", DAY, DAY.plusDays(2), AMOUNT, Money.won(0), "KRW",
                "SCHEDULED", fileId, 1));
    }

    private long deposit(long fileId, String bankTransactionId, String payoutRef) {
        return deposits.save(new DepositRecord("BANK-001", bankTransactionId, payoutRef, DAY, Money.won(AMOUNT),
                fileId, 1)).id();
    }

    private long groupResult(long fileId, String externalId, long entryId, String status, String groupId) {
        return acquisitions.save(new AcquisitionRecord("A", externalId, "ACQ-" + entryId, AcquisitionKind.PURCHASE,
                Money.won(AMOUNT), status, null, TestTime.BASE_TIME, DAY, false, "EXT-ORIGINAL", groupId, fileId, 1))
                .id();
    }

    private static PayoutGroupKey group(String groupId) {
        return new PayoutGroupKey("A", groupId);
    }

    private void issue(IssueType type, String sourceRef, IssueStatus status) {
        ReconciliationIssue issue = ReconciliationIssue.raise(IssueStage.ACQUISITION, sourceRef, type,
                new Verdict.Raise(IssueStatus.OPEN, null, null, null, "A", null), DAY, TestTime.BASE_TIME);
        if (status == IssueStatus.RESOLVED) {
            issue.resolve(null, TestTime.BASE_TIME);
        }
        if (status == IssueStatus.CLOSED) {
            issue.closeManually("CLOSURE:1", TestTime.BASE_TIME);
        }
        issues.save(issue);
    }

    /** D−2에 결제하고 청구까지 만든 원장. 마지막 대사 뒤에 바뀐 것이 없어 열린 이슈·새 원천 없이는 평가 대상이 아니다. */
    private long oldSettledEntry(String orderRef) {
        testTime.set(TWO_DAYS_AGO);
        long entry = entryId(paidPayment(orderRef), "AUTHORIZE");
        submitJob.run(DAY.minusDays(2), "A", "ops", "테스트");
        testTime.set(TestTime.BASE_TIME);
        return entry;
    }

    @Test
    void collectsEntriesOfDayAndEntriesWithoutRequestAndChangedRequests() {
        testTime.set(TWO_DAYS_AGO);
        long untouched = entryId(paidPayment("O-2"), "AUTHORIZE");
        long changed = entryId(paidPayment("O-5"), "AUTHORIZE");
        submitJob.run(DAY.minusDays(2), "A", "ops", "테스트");
        long requestedToday = entryId(paidPayment("O-4"), "AUTHORIZE");

        testTime.set(TestTime.BASE_TIME);
        long createdToday = entryId(paidPayment("O-1"), "AUTHORIZE");
        submitJob.run(DAY, "A", "ops", "테스트");
        // 원장이 D인 것만으로 잡히게 청구 영업일을 옮긴다
        setRequest(createdToday, "business_date", DAY.minusDays(2));
        // 마지막 대사의 시작과 같은 시각에 바뀐 청구도 포함한다(경계 포함)
        setRequest(changed, "updated_at", utc(LAST_START));

        testTime.set(TWO_DAYS_AGO);
        long paymentWithoutRequest = paidPayment("O-3");
        cancelService.cancel(new CancelCommand(TestCallers.MEMBER,
                "CANCEL-" + paymentWithoutRequest, paymentWithoutRequest));
        long approvalWithoutRequest = entryId(paymentWithoutRequest, "AUTHORIZE");
        long cancelWithoutRequest = entryId(paymentWithoutRequest, "CANCEL");

        testTime.set(TestTime.BASE_TIME.plus(Duration.ofDays(1)));
        paidPayment("O-6");
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.entryIds()).containsExactlyInAnyOrder(createdToday, requestedToday,
                approvalWithoutRequest, cancelWithoutRequest, changed);
        assertThat(targets.authKeys()).containsExactlyInAnyOrder(keyOf(createdToday), keyOf(requestedToday),
                keyOf(approvalWithoutRequest), keyOf(cancelWithoutRequest), keyOf(changed));
        assertThat(keyOf(cancelWithoutRequest).kind()).isEqualTo("CANCEL");
        assertThat(targets.orphanAcquisitionRecordIds()).isEmpty();
        assertThat(targets.importFileIds()).isEmpty();
        // 성공한 대사가 없었으면 모든 청구를 본다
        assertThat(reader.collect(DAY, null).entryIds()).containsExactlyInAnyOrder(createdToday, requestedToday,
                approvalWithoutRequest, cancelWithoutRequest, changed, untouched);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void collectsUnitsReferencedByUnreconciledFiles() {
        long matched = oldSettledEntry("O-1");
        long reconciledOnly = oldSettledEntry("O-2");
        long loading = oldSettledEntry("O-3");
        long otherProvider = oldSettledEntry("O-4");

        long file = insertFile("LOADED", null);
        transaction(file, "A", "AUTH", "R-1");
        transaction(file, "B", "CANCEL", "R-2");
        acquisition(file, "A", "X-1", "ACQ-" + matched);
        long unknown = acquisition(file, "A", "X-2", "ACQ-999999");
        long wrongProvider = acquisition(file, "B", "X-3", "ACQ-" + otherProvider);

        long done = insertFile("LOADED", TestTime.BASE_TIME);
        transaction(done, "A", "AUTH", "R-DONE");
        acquisition(done, "A", "X-4", "ACQ-" + reconciledOnly);
        long unfinished = insertFile("LOADING", null);
        transaction(unfinished, "A", "AUTH", "R-LOADING");
        acquisition(unfinished, "A", "X-5", "ACQ-" + loading);

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.importFileIds()).containsExactly(file);
        assertThat(targets.entryIds()).containsExactly(matched);
        assertThat(targets.authKeys()).containsExactlyInAnyOrder(new AuthKey("A", "AUTH", "R-1"),
                new AuthKey("B", "CANCEL", "R-2"), keyOf(matched));
        assertThat(targets.orphanAcquisitionRecordIds()).containsExactlyInAnyOrder(unknown, wrongProvider);
    }

    @Test
    void collectsUnitsOfOpenIssuesButNotSourceConflicts() {
        long entry = oldSettledEntry("O-1");
        long matchedEntry = oldSettledEntry("O-2");
        long resolvedEntry = oldSettledEntry("O-3");
        long conflictEntry = oldSettledEntry("O-4");
        long reconciled = insertFile("LOADED", TestTime.BASE_TIME);
        long unmatched = acquisition(reconciled, "A", "X:1", "ACQ-999999");
        long matched = acquisition(reconciled, "A", "X-2", "ACQ-" + matchedEntry);

        issue(IssueType.INTERNAL_MISSING, SourceRef.of("AUTH", "A", "R:1%"), IssueStatus.OPEN);
        issue(IssueType.EXTERNAL_MISSING, SourceRef.of("CANCEL", "B", "C-1"), IssueStatus.OPEN);
        issue(IssueType.NOT_ACQUIRED, SourceRef.of("ENTRY", entry), IssueStatus.OPEN);
        issue(IssueType.UNEXPECTED_ACQUISITION, SourceRef.of("ACQREC", "A", "X:1"), IssueStatus.OPEN);
        issue(IssueType.UNEXPECTED_ACQUISITION, SourceRef.of("ACQREC", "A", "X-2"), IssueStatus.OPEN);
        issue(IssueType.SOURCE_CONFLICT, SourceRef.of("ENTRY", conflictEntry), IssueStatus.OPEN);
        issue(IssueType.ACQUISITION_LATE, SourceRef.of("ENTRY", resolvedEntry), IssueStatus.RESOLVED);
        issue(IssueType.SOURCE_FILE_MISSING, SourceRef.of("FILE", "TRANSACTIONS", "A", DAY), IssueStatus.OPEN);
        issue(IssueType.ORPHAN_POINT_RESERVATION, SourceRef.of("RESERVATION", 1), IssueStatus.OPEN);

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.entryIds()).containsExactlyInAnyOrder(entry, matchedEntry);
        assertThat(targets.authKeys()).containsExactlyInAnyOrder(new AuthKey("A", "AUTH", "R:1%"),
                new AuthKey("B", "CANCEL", "C-1"), keyOf(entry), keyOf(matchedEntry));
        assertThat(targets.orphanAcquisitionRecordIds()).containsExactlyInAnyOrder(unmatched, matched);
        assertThat(targets.importFileIds()).isEmpty();
    }

    @Test
    void acquisitionIssueDoesNotFollowRequestOfAnotherProvider() {
        long entry = oldSettledEntry("O-1");
        long reconciled = insertFile("LOADED", TestTime.BASE_TIME);
        // 청구는 A의 것인데 같은 요청 ID를 B가 돌려줬다
        long wrongProvider = acquisition(reconciled, "B", "X-1", "ACQ-" + entry);
        issue(IssueType.UNEXPECTED_ACQUISITION, SourceRef.of("ACQREC", "B", "X-1"), IssueStatus.OPEN);

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.orphanAcquisitionRecordIds()).containsExactly(wrongProvider);
        assertThat(targets.entryIds()).isEmpty();
    }

    @Test
    void depositReferencedByIssuesInDifferentBatchesIsCollectedOnce() {
        long reconciled = insertFile("LOADED", TestTime.BASE_TIME);
        long open = deposit(reconciled, "BT-1", "A:G-DEPOSIT");
        issue(IssueType.UNMATCHED_DEPOSIT, SourceRef.of("DEPOSIT", "BANK-001", "BT-1"), IssueStatus.OPEN);
        for (int i = 0; i < SqlBatches.SIZE; i++) {
            issue(IssueType.UNMATCHED_DEPOSIT, SourceRef.of("DEPOSIT", "BANK-001", "BT-NONE-" + i), IssueStatus.OPEN);
        }
        // 같은 입금의 다른 유형 이슈가 다음 묶음에 든다
        issue(IssueType.DEPOSIT_SHORT, SourceRef.of("DEPOSIT", "BANK-001", "BT-1"), IssueStatus.OPEN);

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.depositIds()).containsExactly(open);
    }

    @Test
    void newPayoutAcquisitionAndDepositRowsPointToTheirGroups() {
        long file = insertFile("LOADED", null);
        payout(file, "G-PAYOUT");
        groupResult(file, "X-1", 999_999, "ACQUIRED", "G-RESULT");
        long known = deposit(file, "BT-1", "A:G-DEPOSIT");
        long malformed = deposit(file, "BT-2", "garbage");

        long unfinished = insertFile("LOADING", null);
        payout(unfinished, "G-LOADING-PAYOUT");
        deposit(unfinished, "BT-3", "A:G-LOADING-DEPOSIT");

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.payoutGroups()).containsExactlyInAnyOrder(group("G-PAYOUT"), group("G-RESULT"),
                group("G-DEPOSIT"));
        assertThat(targets.depositIds()).containsExactlyInAnyOrder(known, malformed);
    }

    @Test
    void orphanAcquiredResultStillCollectsItsGroup() {
        long file = insertFile("LOADED", null);
        long orphan = groupResult(file, "X-1", 999_999, "ACQUIRED", "G-ORPHAN");

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.orphanAcquisitionRecordIds()).containsExactly(orphan);
        assertThat(targets.payoutGroups()).containsExactly(group("G-ORPHAN"));
    }

    @Test
    void openPayoutAndDepositIssuesAreReevaluated() {
        long reconciled = insertFile("LOADED", TestTime.BASE_TIME);
        long open = deposit(reconciled, "BT:1", "A:G-DEPOSIT");
        deposit(reconciled, "BT-2", "A:G-RESOLVED-DEPOSIT");

        issue(IssueType.PAYOUT_MISSING, SourceRef.of("PAYOUT", "A", "G:1%"), IssueStatus.OPEN);
        issue(IssueType.UNMATCHED_DEPOSIT, SourceRef.of("DEPOSIT", "BANK-001", "BT:1"), IssueStatus.OPEN);
        issue(IssueType.UNMATCHED_DEPOSIT, SourceRef.of("DEPOSIT", "BANK-001", "BT-NONE"), IssueStatus.OPEN);
        issue(IssueType.UNMATCHED_DEPOSIT, SourceRef.of("DEPOSIT", "BANK-001", "BT-2"), IssueStatus.RESOLVED);
        issue(IssueType.PAYOUT_HELD, SourceRef.of("PAYOUT", "A", "G-RESOLVED"), IssueStatus.RESOLVED);

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.payoutGroups()).containsExactlyInAnyOrder(group("G:1%"), group("G-DEPOSIT"));
        assertThat(targets.depositIds()).containsExactly(open);
    }

    @Test
    void changedRequestCollectsGroupsOfAllItsAcquiredResults() {
        long entry = oldSettledEntry("O-1");
        long reconciled = insertFile("LOADED", TestTime.BASE_TIME);
        groupResult(reconciled, "X-1", entry, "ACQUIRED", "G-FIRST");
        // 인정 결과가 아닌 둘째 결과의 그룹도 첫 결과가 바뀌면 달라진다
        groupResult(reconciled, "X-2", entry, "ACQUIRED", "G-SECOND");
        groupResult(reconciled, "X-3", entry, "REJECTED", "G-REJECTED");
        groupResult(insertFile("LOADING", null), "X-4", entry, "ACQUIRED", "G-LOADING");
        assertThat(reader.collect(DAY, LAST_START).payoutGroups()).isEmpty();

        setRequest(entry, "updated_at", utc(LAST_START));

        assertThat(reader.collect(DAY, LAST_START).payoutGroups()).containsExactly(group("G-FIRST"),
                group("G-SECOND"));
    }

    @Test
    void closedIssueUnitIsCollectedButClosedSourceConflictIsNot() {
        long entry = oldSettledEntry("O-1");
        long conflictEntry = oldSettledEntry("O-2");
        issue(IssueType.NOT_ACQUIRED, SourceRef.of("ENTRY", entry), IssueStatus.CLOSED);
        issue(IssueType.PAYOUT_HELD, SourceRef.of("PAYOUT", "A", "G-CLOSED"), IssueStatus.CLOSED);
        issue(IssueType.SOURCE_CONFLICT, SourceRef.of("ENTRY", conflictEntry), IssueStatus.CLOSED);

        ReconcileTargets targets = reader.collect(DAY, LAST_START);

        assertThat(targets.entryIds()).containsExactly(entry);
        assertThat(targets.authKeys()).containsExactly(keyOf(entry));
        assertThat(targets.payoutGroups()).containsExactly(group("G-CLOSED"));
    }
}
