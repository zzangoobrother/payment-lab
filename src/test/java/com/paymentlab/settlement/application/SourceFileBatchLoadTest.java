package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ProviderTransactionRecord;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordRepository;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestReader;
import com.paymentlab.settlement.infrastructure.ProviderTransactionRecordRepository;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.LedgerRows.Card;
import com.paymentlab.support.StatementLog;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 청크 단위로 묶어 적재해도 건수, 이슈, 저장 값이 한 줄씩 저장할 때와 같다(5c 설계 5.7, B-10, B-10a). */
@Import(StatementLog.class)
@TestPropertySource(properties = "settlement.import.chunk-size=3")
class SourceFileBatchLoadTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    SourceFileImporter importer;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    ProviderTransactionRecordRepository transactions;
    @Autowired
    AcquisitionRecordRepository acquisitions;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    StatementLog statements;
    @Autowired
    AcquisitionRequestReader requestReader;
    @Autowired
    PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    SettlementHooks hooks;

    private LedgerRows rows;

    @BeforeEach
    void setUpRows() {
        rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
    }

    private ImportSummary load(SourceType type, byte[] content) {
        AtomicReference<ImportSummary> summary = new AtomicReference<>();
        runner.run(new JobRequest(JobType.valueOf("IMPORT_" + type.name()), DAY, "A", "ops", "테스트"),
                run -> summary.set(importer.importFile(type, "A", DAY, content, run)));
        return summary.get();
    }

    private static byte[] file(SourceType type, String columns, List<List<String>> lines) {
        CsvTamper csv = CsvTamper.of(("HEADER," + type + ",A," + DAY + ",FINAL\n" + columns + "\nTRAILER,0,0\n")
                .getBytes(StandardCharsets.UTF_8));
        lines.forEach(csv::addRow);
        return csv.build();
    }

    private static byte[] transactionFile(List<List<String>> lines) {
        return file(SourceType.TRANSACTIONS,
                "kind,extTxId,merchantRequestId,originalExtTxId,amount,occurredAt", lines);
    }

    private static byte[] acquisitionFile(List<List<String>> lines) {
        return file(SourceType.ACQUISITIONS, "externalAcquisitionId,requestId,kind,originalExtTxId,amount,status,"
                + "rejectCode,acquiredAt,acquisitionDate,payoutGroupId", lines);
    }

    private static List<String> auth(String extTxId, long amount) {
        return Arrays.asList("AUTH", extTxId, "REQ-" + extTxId, "", Long.toString(amount), DAY + "T01:00:00Z");
    }

    private static List<String> acquired(String externalId, String requestId, long amount) {
        return Arrays.asList(externalId, requestId, "PURCHASE", "ORIGINAL-" + externalId, Long.toString(amount),
                "ACQUIRED", "", DAY + "T02:00:00Z", DAY.toString(), "GROUP-1");
    }

    /** 원천 종류마다 같은 키를 금액만 바꿔 만든다. */
    private static List<String> line(SourceType type, String key, long amount) {
        return type == SourceType.TRANSACTIONS ? auth(key, amount) : acquired(key, "ACQ-" + key, amount);
    }

    private static byte[] file(SourceType type, List<List<String>> lines) {
        return type == SourceType.TRANSACTIONS ? transactionFile(lines) : acquisitionFile(lines);
    }

    private long recordCount(SourceType type) {
        return type == SourceType.TRANSACTIONS ? transactions.count() : acquisitions.count();
    }

    private void clearImports() {
        for (String table : List.of("reconciliation_issue", "acquisition_record", "provider_transaction_record",
                "import_file", "settlement_job_run")) {
            jdbcTemplate.execute("DELETE FROM " + table);
        }
    }

    @Test
    void duplicateInsideAChunk() {
        for (SourceType type : List.of(SourceType.TRANSACTIONS, SourceType.ACQUISITIONS)) {
            clearImports();

            ImportSummary summary = load(type, file(type, List.of(line(type, "K1", 100), line(type, "K1", 100))));

            assertThat(summary.inserted()).isEqualTo(1);
            assertThat(summary.duplicates()).isEqualTo(1);
            assertThat(summary.conflicts()).isZero();
            assertThat(recordCount(type)).isEqualTo(1);
            assertThat(issues.count()).isZero();
        }
    }

    @Test
    void conflictInsideAChunk() {
        for (SourceType type : List.of(SourceType.TRANSACTIONS, SourceType.ACQUISITIONS)) {
            clearImports();

            // 머리행과 컬럼 행 다음이므로 두 줄의 번호는 3, 4다
            ImportSummary summary = load(type, file(type, List.of(line(type, "K1", 100), line(type, "K1", 110))));

            assertThat(summary.inserted()).isEqualTo(1);
            assertThat(summary.conflicts()).isEqualTo(1);
            assertThat(summary.duplicates()).isZero();
            assertThat(issues.findAll()).singleElement().satisfies(issue -> {
                assertThat(issue.issueType()).isEqualTo(IssueType.SOURCE_CONFLICT);
                assertThat(issue.stage()).isEqualTo(type == SourceType.TRANSACTIONS
                        ? IssueStage.AUTHORIZATION : IssueStage.ACQUISITION);
                assertThat(issue.expectedAmount()).isEqualTo(100);
                assertThat(issue.actualAmount()).isEqualTo(110);
                assertThat(SourceRef.parts(issue.sourceRef()).getLast()).isEqualTo("4");
            });
            // 앞 줄이 인정된다(B-10a)
            assertThat(amounts(type)).containsExactly(Money.won(100));
        }
    }

    private List<Money> amounts(SourceType type) {
        return type == SourceType.TRANSACTIONS
                ? transactions.findAll().stream().map(ProviderTransactionRecord::amount).toList()
                : acquisitions.findAll().stream().map(AcquisitionRecord::amount).toList();
    }

    /** 건수와, 줄 번호를 뺀 이슈. */
    private record Result(int inserted, int duplicates, int conflicts, List<List<Object>> issues) {
    }

    private Result resultOf(SourceType type, List<List<String>> lines) {
        clearImports();
        ImportSummary summary = load(type, file(type, lines));
        List<List<Object>> found = issues.findAll().stream().map(SourceFileBatchLoadTest::withoutLine).toList();
        return new Result(summary.inserted(), summary.duplicates(), summary.conflicts(), found);
    }

    private static List<Object> withoutLine(ReconciliationIssue issue) {
        List<String> parts = SourceRef.parts(issue.sourceRef());
        // 끝의 두 요소는 파일 ID와 줄 번호다
        return List.of(issue.stage(), parts.subList(0, parts.size() - 2), issue.expectedAmount(),
                issue.actualAmount());
    }

    @Test
    void sameKeyAcrossChunksGivesSameCounts() {
        for (SourceType type : List.of(SourceType.TRANSACTIONS, SourceType.ACQUISITIONS)) {
            for (long second : new long[] {100, 110}) {
                List<String> first = line(type, "K1", 100);
                List<String> again = line(type, "K1", second);
                List<String> other = line(type, "K2", 200);
                List<String> another = line(type, "K3", 300);

                // 청크는 3줄이다. 앞은 K1 두 줄이 첫 청크에, 뒤는 셋째 줄과 넷째 줄로 갈린다
                Result together = resultOf(type, List.of(first, again, other, another));
                Result apart = resultOf(type, List.of(other, another, first, again));

                assertThat(apart).isEqualTo(together);
                assertThat(together.inserted()).isEqualTo(3);
                assertThat(together.duplicates() + together.conflicts()).isEqualTo(1);
            }
        }
    }

    /** 원장 하나의 승인 청구. 보낸 횟수를 정한다. */
    private String requestOf(String provider, int submitCount) {
        Card card = rows.card(provider);
        rows.request(card.entryId(), provider, "PURCHASE", "ACCEPTED");
        jdbcTemplate.update("UPDATE acquisition_request SET submit_count = ? WHERE payment_entry_id = ?", submitCount,
                card.entryId());
        return LedgerRows.acquisitionRequestId(card.entryId());
    }

    private boolean precededSubmission(String externalId) {
        return acquisitions.findAll().stream()
                .filter(record -> record.externalAcquisitionId().equals(externalId))
                .findFirst().orElseThrow().precededSubmission();
    }

    @Test
    void otherProvidersRequestIsNotMatched() {
        String requestOfB = requestOf("B", 1);

        load(SourceType.ACQUISITIONS, acquisitionFile(List.of(acquired("AQ-1", requestOfB, 100))));

        assertThat(precededSubmission("AQ-1")).isTrue();
    }

    @Test
    void sentRequestIsNotPreceded() {
        String sent = requestOf("A", 1);
        String created = requestOf("A", 0);

        load(SourceType.ACQUISITIONS,
                acquisitionFile(List.of(acquired("AQ-1", sent, 100), acquired("AQ-2", created, 100))));

        assertThat(precededSubmission("AQ-1")).isFalse();
        assertThat(precededSubmission("AQ-2")).isTrue();
    }

    private static boolean locksRequests(String sql) {
        String lower = sql.toLowerCase(Locale.ROOT);
        return lower.contains("acquisition_request") && lower.contains("for update");
    }

    @Test
    void existingRowsDoNotLockRequests() {
        List<String> first = acquired("AQ-1", requestOf("A", 1), 100);
        List<String> second = acquired("AQ-2", requestOf("A", 1), 200);
        List<String> firstSql = statements.capture(
                () -> load(SourceType.ACQUISITIONS, acquisitionFile(List.of(first, second))));
        // 새 행을 적재할 때는 청구를 잠근다
        assertThat(firstSql).anyMatch(SourceFileBatchLoadTest::locksRequests);

        AtomicReference<ImportSummary> summary = new AtomicReference<>();
        List<String> againSql = statements.capture(() -> summary.set(
                load(SourceType.ACQUISITIONS, acquisitionFile(List.of(second, first)))));

        assertThat(summary.get().duplicates()).isEqualTo(2);
        assertThat(againSql).isNotEmpty().noneMatch(SourceFileBatchLoadTest::locksRequests);
    }

    /** 청구를 IN으로 잠가도 대상이 아닌 청구는 잠기지 않아 전송(TX-A)이 기다리지 않는다. */
    @Test
    void locksOnlyTheAskedRequests() {
        // 대상이 테이블 대부분이면 전체를 훑는 계획이 나올 수 있는 모양이다
        List<String> asked = List.of(requestOf("A", 0), requestOf("A", 1), requestOf("A", 2), requestOf("A", 1));
        String otherOfA = requestOf("A", 0);
        String otherOfB = requestOf("B", 0);
        TransactionTemplate holder = new TransactionTemplate(transactionManager);
        TransactionTemplate other = new TransactionTemplate(transactionManager);
        other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        holder.executeWithoutResult(status -> {
            assertThat(requestReader.lockSubmitCounts("A", asked))
                    .containsOnly(Map.entry(asked.get(0), 0), Map.entry(asked.get(1), 1),
                            Map.entry(asked.get(2), 2), Map.entry(asked.get(3), 1));
            for (String requestId : List.of(otherOfA, otherOfB)) {
                other.executeWithoutResult(inner -> assertThat(lockNow(requestId)).isEqualTo(requestId));
            }
            assertThatThrownBy(() -> other.executeWithoutResult(inner -> lockNow(asked.getFirst())))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("NOWAIT");
        });
    }

    private String lockNow(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT request_id FROM acquisition_request WHERE request_id = ? FOR UPDATE NOWAIT", String.class,
                requestId);
    }

    @Test
    void resumeAfterInterruptedChunk() {
        for (SourceType type : List.of(SourceType.TRANSACTIONS, SourceType.ACQUISITIONS)) {
            clearImports();
            List<List<String>> lines = new ArrayList<>();
            for (int i = 1; i <= 7; i++) {
                lines.add(line(type, "K" + i, 100 * i));
            }
            byte[] content = file(type, lines);
            doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
            assertThatThrownBy(() -> load(type, content))
                    .isInstanceOf(IllegalStateException.class).hasMessage("중단");
            reset(hooks);
            assertThat(recordCount(type)).isEqualTo(3);

            ImportSummary resumed = load(type, content);

            assertThat(resumed.inserted()).isEqualTo(7);
            assertThat(resumed.duplicates()).isZero();
            assertThat(resumed.conflicts()).isZero();
            assertThat(recordCount(type)).isEqualTo(7);
        }
    }

    @Test
    void recordsReadBackAsJpaWroteThem() {
        // 파일 ID와 줄 번호가 우연히 같으면 두 열이 바뀌어도 드러나지 않는다
        jdbcTemplate.execute("ALTER TABLE import_file AUTO_INCREMENT = 1000");
        byte[] transactionContent = transactionFile(List.of(
                Arrays.asList("AUTH", "EXT-1", "MREQ-1", "", "101", DAY + "T01:02:03.123456789Z"),
                Arrays.asList("CANCEL", "EXT-2", "MREQ-2", "ORIG-2", "102", DAY + "T04:05:06.000007Z")));
        byte[] acquisitionContent = acquisitionFile(List.of(
                Arrays.asList("AQ-1", "RQ-1", "PURCHASE", "OR-1", "201", "ACQUIRED", "",
                        DAY + "T07:08:09.987654321Z", DAY.toString(), "PG-1"),
                Arrays.asList("AQ-2", "RQ-2", "REFUND", "OR-2", "202", "REJECTED", "RC-2",
                        DAY + "T10:11:12.000001Z", DAY.toString(), "")));
        long transactionFileId;
        long acquisitionFileId;
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
            transactionFileId = load(SourceType.TRANSACTIONS, transactionContent).importFileId();
            acquisitionFileId = load(SourceType.ACQUISITIONS, acquisitionContent).importFileId();
        } finally {
            TimeZone.setDefault(original);
        }

        assertThat(transactions.findAll())
                .usingRecursiveFieldByFieldElementComparatorIgnoringFields("id")
                .containsExactly(
                        new ProviderTransactionRecord("A", "AUTH", "EXT-1", "MREQ-1", null, Money.won(101),
                                Instant.parse(DAY + "T01:02:03.123456Z"), DAY, transactionFileId, 3),
                        new ProviderTransactionRecord("A", "CANCEL", "EXT-2", "MREQ-2", "ORIG-2", Money.won(102),
                                Instant.parse(DAY + "T04:05:06.000007Z"), DAY, transactionFileId, 4));
        assertThat(acquisitions.findAll())
                .usingRecursiveFieldByFieldElementComparatorIgnoringFields("id")
                .containsExactly(
                        new AcquisitionRecord("A", "AQ-1", "RQ-1", AcquisitionKind.PURCHASE, Money.won(201),
                                "ACQUIRED", null, Instant.parse(DAY + "T07:08:09.987654Z"), DAY, true, "OR-1",
                                "PG-1", acquisitionFileId, 3),
                        new AcquisitionRecord("A", "AQ-2", "RQ-2", AcquisitionKind.REFUND, Money.won(202),
                                "REJECTED", "RC-2", Instant.parse(DAY + "T10:11:12.000001Z"), DAY, true, "OR-2",
                                null, acquisitionFileId, 4));
    }
}
