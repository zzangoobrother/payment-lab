package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.settlement.application.AcquisitionFacts;
import com.paymentlab.settlement.application.AcquisitionRules;
import com.paymentlab.settlement.application.AuthKey;
import com.paymentlab.settlement.application.AuthorizationFacts;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.application.ReconcileScope;
import com.paymentlab.settlement.application.ReconcileTargets;
import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.Verdict;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.StatementLog;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 정산 판정의 입력을 묶어 읽기(5c 설계 5.1, 5.2). 원장은 SQL로 직접 넣는다. */
@Import(StatementLog.class)
class FactsReaderBatchTest extends IntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final long AMOUNT = 10_000;

    @Autowired
    StatementLog statements;
    @Autowired
    CardLedgerReader ledger;
    @Autowired
    AcquisitionRequestReader requestReader;
    @Autowired
    AcquisitionRecordReader recordReader;
    @Autowired
    TransactionRecordReader transactionReader;
    @Autowired
    AcquisitionFactsReader acquisitionFacts;
    @Autowired
    AuthorizationFactsReader authorizationFacts;
    @Autowired
    ReconcileTargetReader targetReader;
    @Autowired
    AcquisitionRecordRepository records;
    @Autowired
    PlatformTransactionManager transactionManager;

    private int sequence;

    /** 카드 승인 원장 하나와 그 결제. */
    private record Card(String provider, long legId, long entryId, String requestId, String extTxId) {
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
    }

    private long lastId() {
        return jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    /** LAST_INSERT_ID는 연결마다라 삽입과 조회를 한 트랜잭션에 묶는다. */
    private long insert(String sql, Object... args) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            jdbcTemplate.update(sql, args);
            return lastId();
        });
    }

    private Card card(String provider) {
        int no = ++sequence;
        String requestId = "PAY-" + no;
        long paymentId = insert("""
                INSERT INTO payment (order_ref, channel, member_id, amount, currency, status, version, created_at,
                    updated_at) VALUES (?, 'ONLINE', 1, ?, 'KRW', 'PAID', 0, ?, ?)""",
                "O-" + no, AMOUNT, now(), now());
        long legId = insert("""
                INSERT INTO payment_leg (payment_id, method, amount, status, version)
                VALUES (?, 'CARD', ?, 'PAID', 0)""", paymentId, AMOUNT);
        long entryId = entry(provider, legId, "AUTHORIZE", requestId, "EXT-" + no);
        return new Card(provider, legId, entryId, requestId, "EXT-" + no);
    }

    private long entry(String provider, long legId, String action, String requestId, String extTxId) {
        long attemptId = insert("""
                INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id, ext_tx_id,
                    amount, status, version, created_at, updated_at)
                VALUES (?, ?, 1, ?, ?, ?, ?, 'SUCCEEDED', 0, ?, ?)""",
                legId, action, provider, requestId, extTxId, AMOUNT, now(), now());
        return insert("""
                INSERT INTO payment_entry (leg_id, attempt_id, action, amount, source_ref, created_at)
                VALUES (?, ?, ?, ?, ?, ?)""", legId, attemptId, action, AMOUNT, "E-" + attemptId, now());
    }

    private long cancel(Card card) {
        return entry(card.provider(), card.legId(), "CANCEL", "C-" + card.requestId(), "C-" + card.extTxId());
    }

    private void request(long entryId, String provider, String kind, String status) {
        jdbcTemplate.update("""
                INSERT INTO acquisition_request (request_id, payment_entry_id, kind, provider, merchant_id, amount,
                    status, business_date, submit_count, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'M001', ?, ?, ?, 1, 0, ?, ?)""",
                "ACQ-" + entryId, entryId, kind, provider, AMOUNT, status, DAY, now(), now());
    }

    private long file(String type, String provider, String status) {
        return insert("""
                INSERT INTO import_file (source_type, source, business_date, content_hash, content, row_count,
                    inserted_count, duplicate_count, conflict_count, status, completeness, imported_by, created_at)
                VALUES (?, ?, ?, ?, 'x', 1, 1, 0, 0, ?, 'FINAL', 'ops', ?)""",
                type, provider, DAY, "H-" + ++sequence, status, now());
    }

    private long result(long fileId, String provider, String externalId, long entryId, String kind, long amount,
            String status, String originalExtTxId) {
        return insert("""
                INSERT INTO acquisition_record (provider, external_acquisition_id, request_id, kind, amount, status,
                    acquired_at, business_date, preceded_submission, original_ext_tx_id, payout_group_id,
                    import_file_id, line_no)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?, ?, 2)""",
                provider, externalId, "ACQ-" + entryId, kind, amount, status, now(), DAY, originalExtTxId,
                "ACQUIRED".equals(status) ? "G-1" : null, fileId);
    }

    private long transaction(long fileId, Card card) {
        return insert("""
                INSERT INTO provider_transaction_record (provider, kind, ext_tx_id, merchant_request_id, amount,
                    occurred_at, business_date, import_file_id, line_no)
                VALUES (?, 'AUTH', ?, ?, ?, ?, ?, ?, 2)""",
                card.provider(), card.extTxId(), card.requestId(), AMOUNT, now(), DAY, fileId);
    }

    private static AuthKey keyOf(Card card) {
        return new AuthKey(card.provider(), "AUTH", card.requestId());
    }

    private ReconcileScope scope() {
        return new ReconcileScope(DAY, DAY, testTime.now(), null);
    }

    private Map<AuthKey, AuthorizationFacts> readAuth(List<AuthKey> keys) {
        return authorizationFacts.readAll(keys, scope(), authorizationFacts.loadedTransactionDates());
    }

    /** 승인 원장 count건. 청구, 매입 결과, 거래 내역이 모두 있다. */
    private List<Card> acquiredCards(int count) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            long acquisitions = file("ACQUISITIONS", "A", "LOADED");
            long transactions = file("TRANSACTIONS", "A", "LOADED");
            List<Card> cards = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Card card = card("A");
                request(card.entryId(), "A", "PURCHASE", "ACCEPTED");
                result(acquisitions, "A", "AQ-" + card.entryId(), card.entryId(), "PURCHASE", AMOUNT, "ACQUIRED",
                        card.extTxId());
                transaction(transactions, card);
                cards.add(card);
            }
            return cards;
        });
    }

    @Test
    void emptyInputSendsNothing() {
        List<String> sent = statements.capture(() -> {
            assertThat(ledger.findEntries(List.of())).isEmpty();
            assertThat(ledger.findCancelEntryIds(List.of())).isEmpty();
            assertThat(ledger.findAuthorizationEntryIds(List.of())).isEmpty();
            assertThat(requestReader.byEntryIds(List.of())).isEmpty();
            assertThat(requestReader.byRequestIds(List.of())).isEmpty();
            assertThat(recordReader.loadedByRequestIds("A", List.of())).isEmpty();
            assertThat(recordReader.loadedByIds(List.of())).isEmpty();
            assertThat(recordReader.loadedByExternalIds("A", List.of())).isEmpty();
            assertThat(transactionReader.loadedByRequestIds("A", "AUTH", List.of())).isEmpty();
            assertThat(acquisitionFacts.readAll(List.of(), DAY)).isEmpty();
            assertThat(readAuth(List.of())).isEmpty();
            SqlBatches.insert(jdbcTemplate, "orders", List.of("order_ref"), List.of());
        });

        assertThat(sent).isEmpty();
    }

    @Test
    void batchEqualsOneByOne() {
        long acquisitions = file("ACQUISITIONS", "A", "LOADED");
        long acquisitionsB = file("ACQUISITIONS", "B", "LOADED");
        long transactions = file("TRANSACTIONS", "A", "LOADED");

        Card approved = card("A");
        request(approved.entryId(), "A", "PURCHASE", "ACCEPTED");
        result(acquisitions, "A", "AQ-1", approved.entryId(), "PURCHASE", AMOUNT, "ACQUIRED", approved.extTxId());
        transaction(transactions, approved);

        Card canceled = card("B");
        request(canceled.entryId(), "B", "PURCHASE", "ACCEPTED");
        long cancelEntry = cancel(canceled);
        request(cancelEntry, "B", "REFUND", "ACCEPTED");
        result(acquisitionsB, "B", "AQ-2", cancelEntry, "REFUND", AMOUNT, "ACQUIRED", canceled.extTxId());

        Card noRequest = card("A");

        Card duplicate = card("A");
        request(duplicate.entryId(), "A", "PURCHASE", "ACCEPTED");
        result(acquisitions, "A", "AQ-3", duplicate.entryId(), "PURCHASE", AMOUNT, "ACQUIRED", duplicate.extTxId());
        result(acquisitions, "A", "AQ-4", duplicate.entryId(), "PURCHASE", AMOUNT, "ACQUIRED", duplicate.extTxId());

        Card rejected = card("A");
        request(rejected.entryId(), "A", "PURCHASE", "ACCEPTED");
        result(acquisitions, "A", "AQ-5", rejected.entryId(), "PURCHASE", AMOUNT, "REJECTED", null);

        Card kindMismatch = card("A");
        request(kindMismatch.entryId(), "A", "PURCHASE", "ACCEPTED");
        result(acquisitions, "A", "AQ-6", kindMismatch.entryId(), "REFUND", AMOUNT, "ACQUIRED",
                kindMismatch.extTxId());

        Card otherProvider = card("A");
        request(otherProvider.entryId(), "A", "PURCHASE", "ACCEPTED");
        result(acquisitionsB, "B", "AQ-7", otherProvider.entryId(), "PURCHASE", AMOUNT, "ACQUIRED",
                otherProvider.extTxId());

        List<Long> entryIds = List.of(approved.entryId(), canceled.entryId(), cancelEntry, noRequest.entryId(),
                duplicate.entryId(), rejected.entryId(), kindMismatch.entryId(), otherProvider.entryId());
        Map<Long, AcquisitionFacts> all = acquisitionFacts.readAll(entryIds, DAY);

        assertThat(all.keySet()).containsExactlyElementsOf(entryIds);
        for (long entryId : entryIds) {
            assertThat(all.get(entryId)).isEqualTo(acquisitionFacts.readAll(List.of(entryId), DAY).get(entryId));
        }
        assertThat(all.get(canceled.entryId()).cancelEntryIdOnLeg()).isEqualTo(cancelEntry);
        assertThat(all.get(cancelEntry).originalExtTxId()).isEqualTo(canceled.extTxId());
        assertThat(all.get(cancelEntry).results()).singleElement();
        assertThat(all.get(noRequest.entryId()).request()).isNull();
        assertThat(all.get(duplicate.entryId()).results()).hasSize(2);
        assertThat(all.get(otherProvider.entryId()).results()).isEmpty();
        assertThat(all.get(kindMismatch.entryId()).results()).singleElement()
                .satisfies(view -> assertThat(view.kind()).isEqualTo("REFUND"));
        assertThat(AcquisitionRules.judge(all.get(kindMismatch.entryId())).get(IssueType.ACQUISITION_KIND_MISMATCH))
                .isInstanceOf(Verdict.Raise.class);

        List<AuthKey> keys = List.of(keyOf(approved), keyOf(canceled),
                new AuthKey("B", "CANCEL", "C-" + canceled.requestId()), keyOf(noRequest),
                new AuthKey("A", "AUTH", "UNKNOWN-KEY"));
        Map<AuthKey, AuthorizationFacts> auth = readAuth(keys);

        assertThat(auth.keySet()).containsExactlyElementsOf(keys);
        for (AuthKey key : keys) {
            assertThat(auth.get(key)).isEqualTo(readAuth(List.of(key)).get(key));
        }
        assertThat(auth.get(keyOf(approved)).external()).singleElement();
        assertThat(auth.get(keyOf(approved)).missingFileDates()).isEmpty();
        assertThat(auth.get(keyOf(canceled)).missingFileDates()).containsExactly(DAY);
        assertThat(auth.get(new AuthKey("B", "CANCEL", "C-" + canceled.requestId())).attempt()
                .authorizationExtTxId()).isEqualTo(canceled.extTxId());
        assertThat(auth.get(new AuthKey("A", "AUTH", "UNKNOWN-KEY")).attempt()).isNull();
    }

    @Test
    void statementCountDoesNotGrowInsideABatch() {
        List<Card> cards = acquiredCards(30);
        List<Long> entryIds = cards.stream().map(Card::entryId).toList();
        List<AuthKey> keys = cards.stream().map(FactsReaderBatchTest::keyOf).toList();

        List<String> few = statements.capture(() -> acquisitionFacts.readAll(entryIds.subList(0, 3), DAY));
        List<String> many = statements.capture(() -> acquisitionFacts.readAll(entryIds, DAY));
        List<String> fewAuth = statements.capture(() -> readAuth(keys.subList(0, 3)));
        List<String> manyAuth = statements.capture(() -> readAuth(keys));

        assertThat(few).isNotEmpty();
        assertThat(many).hasSameSizeAs(few);
        assertThat(fewAuth).isNotEmpty();
        assertThat(manyAuth).hasSameSizeAs(fewAuth);
    }

    @Test
    void splitsLongInLists() {
        List<Long> entryIds = new ArrayList<>(acquiredCards(501).stream().map(Card::entryId).toList().reversed());
        List<Map<Long, AcquisitionFacts>> read = new ArrayList<>();

        List<String> sent = statements.capture(() -> read.add(acquisitionFacts.readAll(entryIds, DAY)));

        assertThat(StatementLog.longestInList(sent)).isEqualTo(SqlBatches.SIZE);
        assertThat(read.getFirst()).hasSize(501);
        assertThat(read.getFirst().keySet()).containsExactlyElementsOf(entryIds);
        assertThat(read.getFirst().values()).allSatisfy(facts -> assertThat(facts.results()).hasSize(1));
    }

    @Test
    void authKeysFollowLedgerIdAcrossBatches() {
        List<Card> cards = acquiredCards(501);
        List<Long> shuffled = new ArrayList<>(cards.stream().map(Card::entryId).toList());
        Collections.shuffle(shuffled, new Random(7));
        List<List<AuthKey>> found = new ArrayList<>();

        List<String> sent = statements.capture(
                () -> found.add(targetReader.findAuthKeys(new LinkedHashSet<>(shuffled))));

        assertThat(found.getFirst()).containsExactlyElementsOf(cards.stream().map(FactsReaderBatchTest::keyOf)
                .toList());
        assertThat(StatementLog.longestInList(sent)).isEqualTo(SqlBatches.SIZE);
    }

    @Test
    void payoutGroupsOfAllBatchesAreSortedByBytes() {
        List<Card> cards = acquiredCards(501);
        jdbcTemplate.update("UPDATE import_file SET reconciled_at = ?", now());
        // 첫 묶음의 그룹이 뒤 묶음의 그룹보다 바이트 순으로 뒤다. 대소문자를 무시하면 순서가 반대가 된다
        jdbcTemplate.update("UPDATE acquisition_record SET payout_group_id = 'g-a'");
        jdbcTemplate.update("UPDATE acquisition_record SET payout_group_id = 'G-b' WHERE request_id = ?",
                "ACQ-" + cards.getLast().entryId());
        List<ReconcileTargets> targets = new ArrayList<>();

        List<String> sent = statements.capture(() -> targets.add(targetReader.collect(DAY, null)));

        assertThat(targets.getFirst().payoutGroups()).containsExactly(new PayoutGroupKey("A", "G-b"),
                new PayoutGroupKey("A", "g-a"));
        assertThat(StatementLog.longestInList(sent)).isEqualTo(SqlBatches.SIZE);
    }

    @Test
    void resultsOfOneEntryKeepLoadOrder() {
        long acquisitions = file("ACQUISITIONS", "A", "LOADED");
        Card card = card("A");
        request(card.entryId(), "A", "PURCHASE", "ACCEPTED");
        // 외부 ID의 순서와 적재 순서를 반대로 둔다
        long first = result(acquisitions, "A", "AQ-9", card.entryId(), "PURCHASE", AMOUNT + 1, "ACQUIRED",
                card.extTxId());
        long second = result(acquisitions, "A", "AQ-1", card.entryId(), "PURCHASE", AMOUNT, "ACQUIRED",
                card.extTxId());

        AcquisitionFacts facts = acquisitionFacts.readAll(List.of(card.entryId()), DAY).get(card.entryId());

        assertThat(facts.results()).extracting(AcquisitionFacts.ResultView::recordId).containsExactly(first, second);
        assertThat(facts.results().getFirst().amount()).isEqualTo(Money.won(AMOUNT + 1));
    }

    @Test
    void recordReadersReturnOnlyLoadedRows() {
        long loaded = file("ACQUISITIONS", "A", "LOADED");
        long loading = file("ACQUISITIONS", "A", "LOADING");
        Card card = card("A");
        long visible = result(loaded, "A", "AQ-1", card.entryId(), "PURCHASE", AMOUNT, "ACQUIRED", card.extTxId());
        long hidden = result(loading, "A", "AQ-2", card.entryId(), "PURCHASE", AMOUNT, "ACQUIRED", card.extTxId());
        long refused = result(loaded, "A", "AQ-3", card.entryId(), "PURCHASE", AMOUNT, "REJECTED", null);
        long transactions = file("TRANSACTIONS", "A", "LOADED");
        long record = transaction(transactions, card);
        Card hiddenCard = card("A");
        transaction(file("TRANSACTIONS", "A", "LOADING"), hiddenCard);

        assertThat(recordReader.loadedByRequestIds("A", List.of("ACQ-" + card.entryId()))
                .get("ACQ-" + card.entryId())).extracting(AcquisitionRecordReader.Row::id)
                .containsExactly(visible, refused);
        assertThat(recordReader.loadedAcquiredOfGroup("A", "G-1")).extracting(AcquisitionRecordReader.Row::id)
                .containsExactly(visible);
        assertThat(recordReader.loadedByIds(List.of(visible, hidden))).containsOnlyKeys(visible);
        assertThat(recordReader.loadedByExternalIds("A", List.of("AQ-1", "AQ-2", "aq-3")))
                .containsOnlyKeys("AQ-1");
        assertThat(transactionReader.loadedByRequestIds("A", "AUTH",
                List.of(card.requestId(), hiddenCard.requestId()))
                .values().stream().flatMap(List::stream)).extracting(TransactionRecordReader.Row::id)
                .containsExactly(record);

        // JPA가 읽는 값과 같다
        AcquisitionRecord entity = records.findById(visible).orElseThrow();
        AcquisitionRecordReader.Row row = recordReader.loadedByIds(List.of(visible)).get(visible);
        assertThat(row).isEqualTo(new AcquisitionRecordReader.Row(visible, entity.provider(),
                entity.externalAcquisitionId(), entity.requestId(), AcquisitionKind.PURCHASE, entity.amount(),
                entity.status(), entity.businessDate(), entity.precededSubmission(), entity.originalExtTxId(),
                entity.payoutGroupId()));
    }

    @Test
    void missingEntryFails() {
        Card card = card("A");

        // @Repository의 예외 변환이 감싸므로 원인을 본다. 묶어 읽기 전에도 같았다
        assertThatThrownBy(() -> acquisitionFacts.readAll(List.of(card.entryId(), 999_999L), DAY))
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasMessage("카드 원장이 없습니다: entryId=999999");
    }

    @Test
    void providerIsComparedByBytes() {
        // 결제 테이블의 provider는 대소문자를 구분하지 않는 정렬이다
        Card card = card("a");
        AuthKey upper = new AuthKey("A", "AUTH", card.requestId());
        AuthKey lower = new AuthKey("a", "AUTH", card.requestId());

        Map<AuthKey, AuthorizationFacts> facts = readAuth(List.of(upper, lower));

        assertThat(facts.get(upper).attempt()).isNull();
        assertThat(facts.get(lower).attempt()).isNotNull();
    }

    @Test
    void multiRowInsertKeepsRowOrderAcrossBatches() {
        List<Object[]> rows = IntStream.range(0, 501)
                .mapToObj(i -> new Object[] {"R-" + i, "ONLINE", 1, 1_000, null, now()}).toList();

        List<String> sent = statements.capture(() -> SqlBatches.insert(jdbcTemplate, "orders",
                List.of("order_ref", "channel", "member_id", "amount", "active_payment_id", "created_at"), rows));

        assertThat(sent).hasSize(2);
        assertThat(jdbcTemplate.queryForList("SELECT order_ref FROM orders ORDER BY id", String.class))
                .containsExactlyElementsOf(IntStream.range(0, 501).mapToObj(i -> "R-" + i).toList());
    }
}
