package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRequest;
import com.paymentlab.settlement.domain.AcquisitionRequestStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.LedgerRows.Card;
import com.paymentlab.support.StatementLog;
import com.paymentlab.support.TestTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;

/** 매입 청구를 원장 500건씩 묶어 만들어도 상태, 보류, ID 순서가 원장을 하나씩 처리한 것과 같다(5c 설계 5.8). */
@Import(StatementLog.class)
class AcquisitionRequestBatchTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    AcquisitionRequestCreator creator;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    AcquisitionRequestRepository requests;
    @Autowired
    StatementLog statements;
    @Autowired
    PlatformTransactionManager transactionManager;

    private LedgerRows rows;

    @BeforeEach
    void prepareRows() {
        rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
    }

    private Map<String, Long> create(String provider, LocalDate businessDate) {
        return runner.run(request(provider, businessDate), run -> creator.create(provider, businessDate, run))
                .counts();
    }

    private static JobRequest request(String provider, LocalDate businessDate) {
        return new JobRequest(JobType.SUBMIT_ACQUISITION, businessDate, provider, "ops", "테스트");
    }

    private static Map<String, Long> counts(long created, long netted, long deferred) {
        return Map.of("created", created, "netted", netted, "deferred", deferred);
    }

    /** 앞선 실행이 만든 승인 청구를 가진 원장. */
    private Card requested(String provider, String status) {
        Card card = rows.card(provider);
        rows.request(card.entryId(), provider, "PURCHASE", status);
        return card;
    }

    private String statusOf(long entryId) {
        return jdbcTemplate.queryForList("SELECT status FROM acquisition_request WHERE payment_entry_id = ?",
                String.class, entryId).stream().findFirst().orElse(null);
    }

    private List<Map<String, Object>> requestRows() {
        return jdbcTemplate.queryForList("SELECT * FROM acquisition_request ORDER BY id");
    }

    @Test
    void refundFollowsItsPurchaseStatus() {
        long netted = rows.cancel(requested("A", "NETTED"));
        long rejected = rows.cancel(requested("A", "REJECTED"));
        long accepted = rows.cancel(requested("A", "ACCEPTED"));
        long created = rows.cancel(requested("A", "CREATED"));
        long unknown = rows.cancel(requested("A", "UNKNOWN"));

        assertThat(create("A", DAY)).isEqualTo(counts(1, 2, 2));

        assertThat(statusOf(netted)).isEqualTo("NETTED");
        assertThat(statusOf(rejected)).isEqualTo("NETTED");
        assertThat(statusOf(accepted)).isEqualTo("CREATED");
        assertThat(statusOf(created)).isNull();
        assertThat(statusOf(unknown)).isNull();
    }

    @Test
    void cancelSeesPurchaseCreatedInTheSameBatch() {
        Card card = rows.card("A");
        long cancel = rows.cancel(card);

        assertThat(create("A", DAY)).isEqualTo(counts(0, 2, 0));

        assertThat(statusOf(card.entryId())).isEqualTo("NETTED");
        assertThat(statusOf(cancel)).isEqualTo("NETTED");
    }

    @Test
    void cancelSeesPurchaseCreatedInAnEarlierBatch() {
        // 승인 500건이 첫 묶음을 채우고 취소는 다음 묶음에 든다
        List<Card> cards = rows.together(() -> {
            List<Card> made = new ArrayList<>();
            for (int i = 0; i < 500; i++) {
                made.add(rows.card("A"));
            }
            return made;
        });
        long cancel = rows.cancel(cards.getFirst());

        assertThat(create("A", DAY)).isEqualTo(counts(499, 2, 0));

        assertThat(statusOf(cards.getFirst().entryId())).isEqualTo("NETTED");
        assertThat(statusOf(cancel)).isEqualTo("NETTED");
    }

    @Test
    void idsFollowLedgerOrder() {
        List<Long> authorizations = new ArrayList<>();
        List<Long> cancels = new ArrayList<>();
        rows.together(() -> {
            // 첫 취소의 원장 ID를 승인들 사이에 둬, 청구의 순서가 원장 ID 순만은 아니게 한다
            Card first = rows.card("A");
            authorizations.add(first.entryId());
            cancels.add(rows.cancel(first));
            Card second = rows.card("A");
            authorizations.add(second.entryId());
            for (int i = 2; i < 501; i++) {
                authorizations.add(rows.card("A").entryId());
            }
            cancels.add(rows.cancel(second));
            return null;
        });

        assertThat(create("A", DAY)).isEqualTo(counts(499, 4, 0));

        List<Long> expected = new ArrayList<>(authorizations);
        expected.addAll(cancels);
        assertThat(jdbcTemplate.queryForList("SELECT payment_entry_id FROM acquisition_request ORDER BY id",
                Long.class)).containsExactlyElementsOf(expected);
    }

    @Test
    void rerunCreatesOnlyWhatWasDeferred() {
        Card pending = requested("A", "CREATED");
        long cancel = rows.cancel(pending);
        rows.card("A");
        assertThat(create("A", DAY)).isEqualTo(counts(1, 0, 1));
        jdbcTemplate.update("UPDATE acquisition_request SET status = 'ACCEPTED' WHERE payment_entry_id = ?",
                pending.entryId());
        List<Map<String, Object>> before = requestRows();
        testTime.advance(Duration.ofMinutes(1));

        assertThat(create("A", DAY)).isEqualTo(counts(1, 0, 0));

        List<Map<String, Object>> after = requestRows();
        assertThat(after).hasSize(before.size() + 1);
        assertThat(after.subList(0, before.size())).isEqualTo(before);
        assertThat(after.getLast()).containsEntry("payment_entry_id", cancel)
                .containsEntry("kind", "REFUND")
                .containsEntry("status", "CREATED");
    }

    @Test
    void requestsReadBackAsJpaWroteThem() {
        testTime.set(TestTime.BASE_TIME.plusNanos(123_456_789));
        Card card = rows.card("A");
        // 영업일은 생성 시각의 날짜와 다르게 둔다
        LocalDate businessDate = DAY.plusDays(1);

        create("A", businessDate);

        AcquisitionRequest request = requests.findByPaymentEntryId(card.entryId()).orElseThrow();
        Instant now = TestTime.BASE_TIME.plusNanos(123_456_000);
        assertThat(request.requestId()).isEqualTo("ACQ-" + card.entryId());
        assertThat(request.kind()).isEqualTo(AcquisitionKind.PURCHASE);
        assertThat(request.provider()).isEqualTo("A");
        assertThat(request.merchantId()).isEqualTo("M001");
        assertThat(request.amount()).isEqualTo(Money.won(LedgerRows.AMOUNT));
        assertThat(request.status()).isEqualTo(AcquisitionRequestStatus.CREATED);
        assertThat(request.rejectCode()).isNull();
        assertThat(request.businessDate()).isEqualTo(businessDate);
        assertThat(request.submitCount()).isZero();
        assertThat(request.submittedAt()).isNull();
        assertThat(request.createdAt()).isEqualTo(now);
        assertThat(request.updatedAt()).isEqualTo(now);
        assertThat(jdbcTemplate.queryForObject("SELECT version FROM acquisition_request", Long.class)).isZero();
    }

    /** 원장 3건: 같은 실행에서 상계되는 승인·취소 쌍과, 앞서 접수된 승인의 취소. */
    private void threeEntries(String provider) {
        rows.cancel(rows.card(provider));
        rows.cancel(requested(provider, "ACCEPTED"));
    }

    private List<String> createStatements(String provider, Map<String, Long> expected) {
        AtomicReference<List<String>> sent = new AtomicReference<>();
        Map<String, Long> counts = runner.run(request(provider, DAY),
                run -> sent.set(statements.capture(() -> creator.create(provider, DAY, run)))).counts();
        assertThat(counts).isEqualTo(expected);
        return sent.get();
    }

    @Test
    void statementCountDoesNotGrow() {
        threeEntries("A");
        for (int i = 0; i < 10; i++) {
            threeEntries("B");
        }

        List<String> few = createStatements("A", counts(1, 2, 0));
        List<String> many = createStatements("B", counts(10, 20, 0));

        assertThat(many).hasSameSizeAs(few);
    }
}
