package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.AcquisitionRules;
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
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.LedgerRows.Card;
import com.paymentlab.support.StatementLog;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 지급 그룹의 구성 거래와 딸린 이슈를 묶어 읽는다(5c 설계 5.2, 5.4). 입력은 SQL로 직접 넣는다. */
@Import(StatementLog.class)
class PayoutGroupBatchTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long AMOUNT = LedgerRows.AMOUNT;
    private static final PayoutGroupKey GROUP = new PayoutGroupKey("A", "G-1");

    @Autowired
    PayoutGroupFactsReader reader;
    @Autowired
    GroupIssueReader issueReader;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    EntityManager entityManager;
    @Autowired
    StatementLog statements;
    @Autowired
    PlatformTransactionManager transactionManager;

    private LedgerRows rows;
    private long transactions;
    private long acquisitions;

    @BeforeEach
    void setUpRows() {
        rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
        transactions = rows.file("TRANSACTIONS", "A", "LOADED");
        acquisitions = rows.file("ACQUISITIONS", "A", "LOADED");
    }

    /** 거래 내역까지 맞는 구성 거래 count건. */
    private List<Card> members(int count) {
        return rows.together(() -> IntStream.range(0, count).mapToObj(i -> {
            Card card = rows.card("A");
            rows.transaction(transactions, card, AMOUNT);
            rows.acquired(acquisitions, card, AMOUNT, "G-1");
            return card;
        }).toList());
    }

    /** 대응 청구가 없는 구성 거래. */
    private void orphans(int from, int count) {
        for (int i = from; i < from + count; i++) {
            rows.result(acquisitions, "A", "ORPHAN-" + i, "ACQ-" + (900_000 + i), "PURCHASE", AMOUNT, "ACQUIRED",
                    null, "G-1");
        }
    }

    private PayoutGroupDetail detail() {
        return reader.detail(GROUP, DAY).orElseThrow();
    }

    private List<AttachedIssue> readGroup() {
        return issueReader.attachedTo(GROUP, detail());
    }

    private long save(IssueStage stage, String sourceRef, IssueType type) {
        return issues.save(ReconciliationIssue.raise(stage, sourceRef, type,
                new Verdict.Raise(IssueStatus.OPEN, 10L, 20L, null, "A", null), DAY, testTime.now())).id();
    }

    @Test
    void groupLargerThanABatch() {
        // 원장 순서와 적재 순서가 다르게 넣는다
        List<Card> cards = rows.together(() -> IntStream.range(0, 501).mapToObj(i -> rows.card("A")).toList());
        List<Card> loaded = cards.reversed();
        rows.together(() -> {
            loaded.forEach(card -> {
                rows.transaction(transactions, card, AMOUNT);
                rows.acquired(acquisitions, card, AMOUNT, "G-1");
            });
            return null;
        });
        // 둘째 묶음에 든 구성 거래의 이슈
        Card last = loaded.getLast();
        long entryIssue = save(IssueStage.ACQUISITION, SourceRef.of("ENTRY", last.entryId()),
                IssueType.ACQUISITION_LATE);
        long authIssue = save(IssueStage.AUTHORIZATION, SourceRef.of("AUTH", "A", last.requestId()),
                IssueType.AMOUNT_MISMATCH);
        long conflict = save(IssueStage.AUTHORIZATION,
                SourceRef.of("SRC", "TRANSACTIONS", "A", "AUTH", last.extTxId(), 7, 3), IssueType.SOURCE_CONFLICT);

        List<PayoutGroupDetail> read = new ArrayList<>();
        List<AttachedIssue> attached = new ArrayList<>();
        List<String> sqls = statements.capture(() -> {
            read.add(detail());
            attached.addAll(issueReader.attachedTo(GROUP, read.getFirst()));
        });

        List<Member> members = read.getFirst().members();
        assertThat(members).extracting(Member::entryId)
                .containsExactlyElementsOf(loaded.stream().map(Card::entryId).toList());
        assertThat(members).extracting(Member::recordId).isSorted();
        assertThat(members).allMatch(Member::counted);
        assertThat(read.getFirst().facts().ourNet()).isEqualTo(501 * AMOUNT);
        assertThat(attached).extracting(AttachedIssue::id).containsExactly(entryIssue, authIssue, conflict);
        assertThat(StatementLog.longestInList(sqls)).isEqualTo(SqlBatches.SIZE);
    }

    @Test
    void duplicateAcquisitionKeepsBothMembers() {
        Card card = members(1).getFirst();
        rows.result(acquisitions, "A", "AQ-AGAIN", LedgerRows.acquisitionRequestId(card.entryId()), "PURCHASE",
                AMOUNT + 1, "ACQUIRED", card.extTxId(), "G-1");

        PayoutGroupDetail detail = detail();

        assertThat(detail.members()).extracting(Member::entryId).containsExactly(card.entryId(), card.entryId());
        assertThat(detail.members()).extracting(Member::counted).containsExactly(true, false);
        assertThat(detail.members()).extracting(Member::exclusion)
                .containsExactly(null, AcquisitionRules.Exclusion.NOT_FIRST);
        assertThat(detail.facts().ourNet()).isEqualTo(AMOUNT);
    }

    @Test
    void requestOfAnotherProviderDoesNotMatch() {
        Card other = rows.card("B");
        rows.request(other.entryId(), "B", "PURCHASE", "ACCEPTED");
        rows.result(acquisitions, "A", "AQ-CROSS", LedgerRows.acquisitionRequestId(other.entryId()), "PURCHASE",
                AMOUNT, "ACQUIRED", null, "G-1");

        Member member = detail().members().getFirst();

        assertThat(member.entryId()).isNull();
        assertThat(member.exclusion()).isEqualTo(AcquisitionRules.Exclusion.NO_REQUEST);
    }

    @Test
    void statementCountDoesNotGrow() {
        members(3);
        orphans(0, 3);
        List<String> few = statements.capture(this::readGroup);
        members(27);
        orphans(3, 27);
        List<String> many = statements.capture(this::readGroup);

        assertThat(detail().members()).hasSize(60);
        assertThat(few).isNotEmpty();
        assertThat(many).hasSameSizeAs(few);
    }

    @Test
    void writeTransactionKeepsSessionSmall() {
        members(30);
        rows.payout(rows.file("PAYOUTS", "A", "LOADED"), "A", "G-1", 30 * AMOUNT, 0);
        rows.deposit(rows.file("DEPOSITS", "BANK-001", "LOADED"), "A", "G-1", 30 * AMOUNT);

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            PayoutGroupDetail detail = detail();
            issueReader.attachedTo(GROUP, detail);

            assertThat(detail.members()).hasSize(30);
            assertThat(entityManager.unwrap(SharedSessionContractImplementor.class).getPersistenceContext()
                    .getNumberOfManagedEntities()).isLessThanOrEqualTo(5);
        });
    }
}
