package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.CloseRules.AttachedIssue;
import com.paymentlab.settlement.application.PayoutGroupDetail;
import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.LedgerRows.Card;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.StatementLog;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;

/** 지급 그룹에 딸린 이슈의 네 묶음(4c 설계 5.3). */
@Import(StatementLog.class)
class GroupIssueReaderTest extends RecoveryScenarios {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    GroupIssueReader reader;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    StatementLog statements;
    @Autowired
    PlatformTransactionManager transactionManager;

    private long save(IssueStage stage, String sourceRef, IssueType type) {
        return issues.save(issue(stage, sourceRef, type)).id();
    }

    private ReconciliationIssue issue(IssueStage stage, String sourceRef, IssueType type) {
        return ReconciliationIssue.raise(stage, sourceRef, type,
                new Verdict.Raise(IssueStatus.OPEN, 10L, 20L, null, "A", null), DAY, testTime.now());
    }

    private static Member member(long id, String externalId, Long entryId) {
        return new Member(id, externalId, "REQ-" + id, "PURCHASE", 1_000, entryId, entryId == null ? null : id,
                entryId == null ? null : 1_000L, entryId != null, null);
    }

    private List<AttachedIssue> attached(String groupId, Member... members) {
        return reader.attachedTo(new PayoutGroupKey("A", groupId),
                new PayoutGroupDetail(null, null, Set.of(DAY), List.of(members), List.of()));
    }

    private List<Long> attachedIds(String groupId, Member... members) {
        return attached(groupId, members).stream().map(AttachedIssue::id).toList();
    }

    /** 승인 키를 가진 실제 원장. */
    private long entryOf(long paymentId) {
        return count("SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id"
                + " WHERE l.payment_id = ? AND e.action = 'AUTHORIZE'", paymentId);
    }

    /** 적재된(LOADED) 거래 내역 행 하나를 직접 넣는다. */
    private void loadedTransaction(String extTxId, String merchantRequestId) {
        LocalDateTime now = LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
        jdbcTemplate.update("""
                INSERT INTO import_file (source_type, source, business_date, content_hash, content, row_count,
                    inserted_count, duplicate_count, conflict_count, status, completeness, imported_by, created_at)
                VALUES ('TRANSACTIONS', 'A', ?, ?, 'x', 1, 1, 0, 0, 'LOADED', 'FINAL', 'ops', ?)""",
                DAY, extTxId, now);
        long fileId = count("SELECT MAX(id) FROM import_file");
        jdbcTemplate.update("""
                INSERT INTO provider_transaction_record (provider, kind, ext_tx_id, merchant_request_id, amount,
                    occurred_at, business_date, import_file_id, line_no)
                VALUES ('A', 'AUTH', ?, ?, 1000, ?, ?, ?, 3)""", extTxId, merchantRequestId, now, DAY, fileId);
    }

    @Test
    void collectsPayoutAcquisitionAuthorizationAndConflictIssuesOfTheGroup() {
        long paymentId = paidPayment("O-1");
        long entryId = entryOf(paymentId);
        String requestId = requestId(paymentId, "AUTHORIZE");
        loadedTransaction("TX-1", requestId);
        List<Long> expected = new ArrayList<>();
        // 지급
        expected.add(save(IssueStage.DEPOSIT, SourceRef.of("PAYOUT", "A", "G-1"), IssueType.PAYOUT_HELD));
        // 매입
        ReconciliationIssue closed = issue(IssueStage.ACQUISITION, SourceRef.of("ENTRY", entryId),
                IssueType.ACQUISITION_AMOUNT_MISMATCH);
        closed.closeManually("CLOSURE:1", testTime.now());
        expected.add(issues.save(closed).id());
        ReconciliationIssue resolved = issue(IssueStage.ACQUISITION, SourceRef.of("ENTRY", entryId),
                IssueType.NOT_ACQUIRED);
        resolved.resolve("x", testTime.now());
        expected.add(issues.save(resolved).id());
        // 승인
        expected.add(save(IssueStage.AUTHORIZATION, SourceRef.of("AUTH", "A", requestId),
                IssueType.AMOUNT_MISMATCH));
        // 원천 상충 셋
        expected.add(save(IssueStage.DEPOSIT, SourceRef.of("SRC", "PAYOUTS", "A", "G-1", 7, 3),
                IssueType.SOURCE_CONFLICT));
        expected.add(save(IssueStage.ACQUISITION, SourceRef.of("SRC", "ACQUISITIONS", "A", "EXT-1", 7, 3),
                IssueType.SOURCE_CONFLICT));
        expected.add(save(IssueStage.AUTHORIZATION, SourceRef.of("SRC", "TRANSACTIONS", "A", "AUTH", "TX-1", 7, 3),
                IssueType.SOURCE_CONFLICT));

        // 같은 원장의 구성 거래가 둘이어도 이슈는 한 번만 나온다
        List<AttachedIssue> found = attached("G-1", member(1, "EXT-1", entryId), member(2, "EXT-2", entryId));

        assertThat(found).extracting(AttachedIssue::id).containsExactlyElementsOf(expected);
        assertThat(found.get(1)).isEqualTo(new AttachedIssue(expected.get(1), IssueStage.ACQUISITION,
                SourceRef.of("ENTRY", entryId), IssueType.ACQUISITION_AMOUNT_MISMATCH, IssueStatus.CLOSED, 10L, 20L));
        assertThat(found.get(2).status()).isEqualTo(IssueStatus.RESOLVED);
    }

    @Test
    void ignoresDepositLayerFileArrivalAndOtherGroupsIssues() {
        long entryId = entryOf(paidPayment("O-1"));
        String groupRef = SourceRef.of("PAYOUT", "A", "G-1");
        save(IssueStage.DEPOSIT, groupRef, IssueType.NOT_DEPOSITED);
        save(IssueStage.DEPOSIT, groupRef, IssueType.DEPOSIT_SHORT);
        save(IssueStage.DEPOSIT, groupRef, IssueType.DEPOSIT_OVER);
        save(IssueStage.DEPOSIT, SourceRef.of("DEPOSIT", "BANK-001", "BT-1"), IssueType.UNMATCHED_DEPOSIT);
        save(IssueStage.DEPOSIT, SourceRef.of("FILE", "PAYOUTS", "A", DAY), IssueType.SOURCE_FILE_MISSING);
        save(IssueStage.INTERNAL, SourceRef.of("RESERVATION", 1), IssueType.ORPHAN_POINT_RESERVATION);
        save(IssueStage.DEPOSIT, SourceRef.of("PAYOUT", "A", "G-2"), IssueType.PAYOUT_HELD);
        save(IssueStage.DEPOSIT, SourceRef.of("PAYOUT", "B", "G-1"), IssueType.PAYOUT_HELD);
        save(IssueStage.ACQUISITION, SourceRef.of("ENTRY", entryId + 1_000), IssueType.NOT_ACQUIRED);
        save(IssueStage.AUTHORIZATION, SourceRef.of("AUTH", "A", "OTHER"), IssueType.AMOUNT_MISMATCH);
        save(IssueStage.DEPOSIT, SourceRef.of("SRC", "DEPOSITS", "BANK-001", "BT-1", 7, 3), IssueType.SOURCE_CONFLICT);
        save(IssueStage.ACQUISITION, SourceRef.of("SRC", "ACQUISITIONS", "A", "EXT-9", 7, 3),
                IssueType.SOURCE_CONFLICT);

        assertThat(attachedIds("G-1", member(1, "EXT-1", entryId))).isEmpty();
    }

    @Test
    void orphanResultUsesItsAcqrecUnit() {
        long expected = save(IssueStage.ACQUISITION, SourceRef.of("ACQREC", "A", "EXT-1"),
                IssueType.UNEXPECTED_ACQUISITION);
        save(IssueStage.ACQUISITION, SourceRef.of("ACQREC", "B", "EXT-1"), IssueType.UNEXPECTED_ACQUISITION);
        // 대응 청구가 있는 구성 거래의 ACQREC 이슈는 매입 단위가 아니다
        save(IssueStage.ACQUISITION, SourceRef.of("ACQREC", "A", "EXT-2"), IssueType.UNEXPECTED_ACQUISITION);
        long entryId = entryOf(paidPayment("O-1"));

        assertThat(attachedIds("G-1", member(1, "EXT-1", null), member(2, "EXT-2", entryId)))
                .containsExactly(expected);
    }

    @Test
    void conflictPrefixDoesNotMatchLongerGroupId() {
        long own = save(IssueStage.DEPOSIT, SourceRef.of("SRC", "PAYOUTS", "A", "G1", 7, 3),
                IssueType.SOURCE_CONFLICT);
        save(IssueStage.DEPOSIT, SourceRef.of("SRC", "PAYOUTS", "A", "G10", 7, 3), IssueType.SOURCE_CONFLICT);
        assertThat(attachedIds("G1")).containsExactly(own);

        // LIKE였다면 '_'와 '%'가 다른 글자에도 맞는다
        long odd = save(IssueStage.DEPOSIT, SourceRef.of("SRC", "PAYOUTS", "A", "H_%", 7, 3),
                IssueType.SOURCE_CONFLICT);
        save(IssueStage.DEPOSIT, SourceRef.of("SRC", "PAYOUTS", "A", "HX%", 7, 3), IssueType.SOURCE_CONFLICT);
        save(IssueStage.DEPOSIT, SourceRef.of("SRC", "PAYOUTS", "A", "H_%25", 7, 3), IssueType.SOURCE_CONFLICT);
        assertThat(attachedIds("H_%")).containsExactly(odd);
    }

    private long saveConflict(IssueStage stage, Object... key) {
        List<Object> parts = new ArrayList<>(List.of(key));
        // 파일 ID와 줄 번호
        parts.add(7);
        parts.add(3);
        return save(stage, SourceRef.of("SRC", parts.toArray()), IssueType.SOURCE_CONFLICT);
    }

    @Test
    void conflictKeysAreMatchedExactly() {
        List<String> externalIds = List.of("X1", "X10", "X1%", "X:1", "X_1");
        Map<String, Long> saved = new LinkedHashMap<>();
        externalIds.forEach(externalId -> saved.put(externalId,
                saveConflict(IssueStage.ACQUISITION, "ACQUISITIONS", "A", externalId)));

        for (String externalId : externalIds) {
            assertThat(attachedIds("G-1", member(1, externalId, null))).as(externalId)
                    .containsExactly(saved.get(externalId));
        }
    }

    @Test
    void otherProvidersConflictsAreIgnored() {
        long own = saveConflict(IssueStage.ACQUISITION, "ACQUISITIONS", "A", "EXT-1");
        saveConflict(IssueStage.ACQUISITION, "ACQUISITIONS", "AB", "EXT-1");
        saveConflict(IssueStage.DEPOSIT, "PAYOUTS", "AB", "G-1");

        assertThat(attachedIds("G-1", member(1, "EXT-1", null))).containsExactly(own);
    }

    @Test
    void conflictsAreReadOncePerSourceType() {
        LedgerRows rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
        long fileId = rows.file("TRANSACTIONS", "A", "LOADED");
        List<Card> cards = new ArrayList<>();
        Member[] members = new Member[30];
        for (int i = 0; i < members.length; i++) {
            Card card = rows.card("A");
            rows.transaction(fileId, card, LedgerRows.AMOUNT);
            cards.add(card);
            members[i] = member(i + 1, "AQ-" + i, card.entryId());
        }
        List<String> without = statements.capture(() -> attached("G-1", members));

        List<Long> expected = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            expected.add(saveConflict(IssueStage.ACQUISITION, "ACQUISITIONS", "A", "AQ-" + i));
            saveConflict(IssueStage.ACQUISITION, "ACQUISITIONS", "A", "OTHER-" + i);
        }
        expected.add(saveConflict(IssueStage.AUTHORIZATION, "TRANSACTIONS", "A", "AUTH",
                cards.getLast().extTxId()));
        List<Long> found = new ArrayList<>();
        List<String> with = statements.capture(() -> found.addAll(attachedIds("G-1", members)));

        assertThat(found).containsExactlyElementsOf(expected);
        // 거래 내역, 매입 결과, 지급 예정 하나씩이다
        assertThat(conflictReads(without)).hasSize(3);
        assertThat(conflictReads(with)).hasSize(3);
        assertThat(with).hasSameSizeAs(without);
    }

    private static List<String> conflictReads(List<String> sqls) {
        return sqls.stream().filter(sql -> sql.contains("issue_type = ?")).toList();
    }
}
