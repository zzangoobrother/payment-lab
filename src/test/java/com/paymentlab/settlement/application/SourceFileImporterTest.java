package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.DepositRecord;
import com.paymentlab.settlement.domain.PayoutRecord;
import com.paymentlab.settlement.domain.Completeness;
import com.paymentlab.settlement.domain.ImportFile;
import com.paymentlab.settlement.domain.ImportFileStatus;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ProviderTransactionRecord;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordRepository;
import com.paymentlab.settlement.infrastructure.DepositRecordRepository;
import com.paymentlab.settlement.infrastructure.PayoutRecordRepository;
import com.paymentlab.settlement.infrastructure.ImportFileRepository;
import com.paymentlab.settlement.infrastructure.ProviderTransactionRecordRepository;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.SourceFileFixtures;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 원천 파일 적재(설계 5.5): 원본 보존, 중복·상충 구분, 중단 파일 선완료를 실제 MySQL로 검증한다. */
// 여러 청크로 나뉘도록 청크를 작게 둔다
@TestPropertySource(properties = "settlement.import.chunk-size=2")
class SourceFileImporterTest extends RecoveryScenarios {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate PREVIOUS_DAY = DAY.minusDays(1);

    @Autowired
    SourceFileImporter importer;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    SettlementGateway settlementGateway;
    @Autowired
    ImportFileRepository files;
    @Autowired
    ProviderTransactionRecordRepository transactions;
    @Autowired
    AcquisitionRecordRepository acquisitions;
    @Autowired
    PayoutRecordRepository payouts;
    @Autowired
    DepositRecordRepository deposits;
    @Autowired
    ReconciliationIssueRepository issues;
    @Autowired
    SettlementJobRunRepository runs;
    @Autowired
    PlatformTransactionManager transactionManager;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    SourceFileParser parser;

    /** 적재 결과와 그 실행의 요약. */
    private record Imported(ImportSummary summary, Map<String, Long> counts) {
    }

    private Imported load(SourceType type, LocalDate businessDate, byte[] content) {
        return load(type, type == SourceType.DEPOSITS ? "BANK-001" : "A", businessDate, content);
    }

    private Imported load(SourceType type, String source, LocalDate businessDate, byte[] content) {
        AtomicReference<ImportSummary> summary = new AtomicReference<>();
        JobType jobType = JobType.valueOf("IMPORT_" + type.name());
        JobRunSummary run = runner.run(new JobRequest(jobType, businessDate, source, "ops", "테스트"),
                context -> summary.set(importer.importFile(type, source, businessDate, content, context)));
        return new Imported(summary.get(), run.counts());
    }

    private Imported load(byte[] content) {
        return load(SourceType.TRANSACTIONS, DAY, content);
    }

    private static List<String> auth(String extTxId, long amount) {
        return auth(extTxId, amount, DAY);
    }

    private static List<String> auth(String extTxId, long amount, LocalDate day) {
        return Arrays.asList("AUTH", extTxId, "REQ-" + extTxId.hashCode(), "", Long.toString(amount),
                day + "T01:00:00Z");
    }

    @SafeVarargs
    private static byte[] transactionFile(LocalDate day, List<String>... rows) {
        CsvTamper csv = CsvTamper.of(("HEADER,TRANSACTIONS,A," + day + ",FINAL\n"
                + "kind,extTxId,merchantRequestId,originalExtTxId,amount,occurredAt\nTRAILER,0,0\n")
                .getBytes(StandardCharsets.UTF_8));
        for (List<String> row : rows) {
            csv.addRow(row);
        }
        return csv.build();
    }

    @SafeVarargs
    private static byte[] transactionFile(List<String>... rows) {
        return transactionFile(DAY, rows);
    }

    private static List<String> acquisition(String externalId, String requestId, long amount) {
        return Arrays.asList(externalId, requestId, "PURCHASE", "ORIGINAL-1", Long.toString(amount), "ACQUIRED", "",
                DAY + "T02:00:00Z", DAY.toString(), "G-" + DAY);
    }

    @SafeVarargs
    private static byte[] acquisitionFile(List<String>... rows) {
        return acquisitionFile(Completeness.FINAL, rows);
    }

    @SafeVarargs
    private static byte[] acquisitionFile(Completeness completeness, List<String>... rows) {
        CsvTamper csv = CsvTamper.of(("HEADER,ACQUISITIONS,A," + DAY + "," + completeness + "\n"
                + "externalAcquisitionId,requestId,kind,originalExtTxId,amount,status,rejectCode,acquiredAt,"
                + "acquisitionDate,payoutGroupId\nTRAILER,0,0\n").getBytes(StandardCharsets.UTF_8));
        for (List<String> row : rows) {
            csv.addRow(row);
        }
        return csv.build();
    }

    /** 두 번째 청크(index 1)를 커밋한 직후에 적재를 끊는다. */
    private void interruptAfterSecondChunk(byte[] content, LocalDate businessDate) {
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(1));
        assertThatThrownBy(() -> load(SourceType.TRANSACTIONS, businessDate, content))
                .isInstanceOf(IllegalStateException.class).hasMessage("중단");
        reset(hooks);
    }

    private List<String> statuses() {
        return jdbcTemplate.queryForList("SELECT status FROM import_file ORDER BY id", String.class);
    }

    private List<String> loadedExtTxIds() {
        return transactions.findAllLoaded().stream().map(ProviderTransactionRecord::extTxId).toList();
    }

    private static Map<String, Long> counts(long files, long inserted, long duplicates, long conflicts) {
        return Map.of("files", files, "inserted", inserted, "duplicates", duplicates, "conflicts", conflicts);
    }

    /** 첫 행 삽입, 중복, 상충, 다른 키가 청크 경계에 걸치는 파일. */
    private static byte[] mixedFile() {
        return transactionFile(auth("T1", 100), auth("T2", 200), auth("T1", 100), auth("T1", 110), auth("T3", 300));
    }

    @Test
    void sameFileTwiceIsNoOpAndReturnsSameCounts() {
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        byte[] content = mixedFile();
        Imported first = load(content);
        LocalDateTime now = LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
        testTime.advance(Duration.ofHours(1));

        Imported second = load(content);

        long id = first.summary().importFileId();
        assertThat(first.summary()).isEqualTo(new ImportSummary(id, ImportFileStatus.LOADED, 3, 1, 1, false));
        assertThat(second.summary()).isEqualTo(new ImportSummary(id, ImportFileStatus.LOADED, 3, 1, 1, true));
        assertThat(first.counts()).isEqualTo(counts(1, 3, 1, 1));
        assertThat(second.counts()).isEqualTo(counts(1, 3, 1, 1));
        assertThat(statuses()).containsExactly("LOADED");
        assertThat(loadedExtTxIds()).containsExactlyInAnyOrder("T1", "T2", "T3");
        assertThat(issues.count()).isEqualTo(1);
        // 원본 바이트와 시각(UTC)이 그대로 남는다
        assertThat(files.findContentById(id)).isEqualTo(content);
        assertThat(jdbcTemplate.queryForObject("SELECT created_at FROM import_file", LocalDateTime.class))
                .isEqualTo(now);
        assertThat(jdbcTemplate.queryForObject("SELECT completed_at FROM import_file", LocalDateTime.class))
                .isEqualTo(now);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void resumedLoadReportsSameCountsAsUninterruptedLoad() {
        byte[] content = mixedFile();
        Imported uninterrupted = load(content);
        jdbcTemplate.execute("DELETE FROM reconciliation_issue");
        jdbcTemplate.execute("DELETE FROM provider_transaction_record");
        jdbcTemplate.execute("DELETE FROM import_file");

        interruptAfterSecondChunk(content, DAY);
        // 두 번 끊겨도 건수가 쌓이지 않는다
        interruptAfterSecondChunk(content, DAY);
        Imported resumed = load(content);

        assertThat(resumed.summary().status()).isEqualTo(ImportFileStatus.LOADED);
        assertThat(resumed.summary().inserted()).isEqualTo(uninterrupted.summary().inserted());
        assertThat(resumed.summary().duplicates()).isEqualTo(uninterrupted.summary().duplicates());
        assertThat(resumed.summary().conflicts()).isEqualTo(uninterrupted.summary().conflicts());
        // 선완료한 파일을 같은 호출이 다시 돌려줘도 실행 요약에는 한 번만 반영한다
        assertThat(resumed.counts()).isEqualTo(uninterrupted.counts());
        assertThat(issues.count()).isEqualTo(1);
    }

    @Test
    void interruptedLoadIsInvisibleThenCompletedOnReimport() {
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        byte[] content = transactionFile(auth("T1", 100), auth("T2", 200), auth("T3", 300), auth("T4", 400),
                auth("T5", 500));

        interruptAfterSecondChunk(content, DAY);

        assertThat(statuses()).containsExactly("LOADING");
        assertThat(transactions.count()).isEqualTo(4);
        assertThat(transactions.findAllLoaded()).isEmpty();
        assertThat(files.findFirstLoadedId(SourceType.TRANSACTIONS, "A", DAY)).isEmpty();
        assertThat(files.findLoadedUnreconciled()).isEmpty();

        Imported resumed = load(content);

        assertThat(statuses()).containsExactly("LOADED");
        assertThat(loadedExtTxIds()).containsExactlyInAnyOrder("T1", "T2", "T3", "T4", "T5");
        assertThat(resumed.counts()).isEqualTo(counts(1, 5, 0, 0));
        long id = resumed.summary().importFileId();
        assertThat(files.findFirstLoadedId(SourceType.TRANSACTIONS, "A", DAY)).contains(id);
        assertThat(files.findLoadedUnreconciled()).extracting(ImportFile::id).containsExactly(id);
        new TransactionTemplate(transactionManager)
                .executeWithoutResult(status -> files.markReconciled(List.of(id), testTime.now()));
        assertThat(files.findLoadedUnreconciled()).isEmpty();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void laterFileFinishesEarlierLoadingFileFirst() {
        byte[] a = transactionFile(auth("T1", 100), auth("T2", 200), auth("T3", 300), auth("T4", 400),
                auth("T5", 500));
        interruptAfterSecondChunk(a, DAY);

        Imported b = load(transactionFile(auth("T5", 500), auth("T6", 600)));

        assertThat(statuses()).containsExactly("LOADED", "LOADED");
        // A가 먼저 끝났으므로 T5는 A의 행이고 B에게는 중복이다
        assertThat(b.summary().inserted()).isEqualTo(1);
        assertThat(b.summary().duplicates()).isEqualTo(1);
        assertThat(b.summary().alreadyKnown()).isFalse();
        assertThat(b.counts()).isEqualTo(counts(2, 6, 1, 0));
        assertThat(loadedExtTxIds()).containsExactlyInAnyOrder("T1", "T2", "T3", "T4", "T5", "T6");
        assertThat(files.findFirstLoadedId(SourceType.TRANSACTIONS, "A", DAY))
                .get().isNotEqualTo(b.summary().importFileId());
    }

    @Test
    void loadingFileOfAnotherBusinessDateIsFinishedFirst() {
        byte[] earlier = transactionFile(PREVIOUS_DAY, auth("P1", 100, PREVIOUS_DAY), auth("P2", 200, PREVIOUS_DAY),
                auth("P3", 300, PREVIOUS_DAY), auth("P4", 400, PREVIOUS_DAY), auth("P5", 500, PREVIOUS_DAY));
        interruptAfterSecondChunk(earlier, PREVIOUS_DAY);

        Imported today = load(transactionFile(auth("T1", 100)));

        assertThat(statuses()).containsExactly("LOADED", "LOADED");
        assertThat(today.counts()).isEqualTo(counts(2, 6, 0, 0));
        assertThat(loadedExtTxIds()).containsExactlyInAnyOrder("P1", "P2", "P3", "P4", "P5", "T1");
    }

    @Test
    void conflictingRowKeepsExistingAndRaisesOneIssuePerRow() {
        load(transactionFile(auth("T1", 100_000)));
        byte[] b = transactionFile(auth("T1", 110_000));
        long bId = load(b).summary().importFileId();
        List<String> changed = Arrays.asList("AUTH", "T1", "OTHER", "", "120000", DAY + "T02:00:00Z");
        long cId = load(transactionFile(auth("T2", 1), changed)).summary().importFileId();

        load(b);

        ProviderTransactionRecord kept = transactions.findByProviderAndKindAndExtTxId("A", "AUTH", "T1").orElseThrow();
        assertThat(kept.amount().value()).isEqualTo(100_000);
        assertThat(issues.count()).isEqualTo(2);
        ReconciliationIssue fromB = conflict(IssueStage.AUTHORIZATION,
                SourceRef.of("SRC", "TRANSACTIONS", "A", "AUTH", "T1", bId, 3));
        assertThat(fromB.expectedAmount()).isEqualTo(100_000);
        assertThat(fromB.actualAmount()).isEqualTo(110_000);
        assertThat(fromB.detail()).isNull();
        assertThat(fromB.provider()).isEqualTo("A");
        assertThat(fromB.businessDate()).isEqualTo(DAY);
        ReconciliationIssue fromC = conflict(IssueStage.AUTHORIZATION,
                SourceRef.of("SRC", "TRANSACTIONS", "A", "AUTH", "T1", cId, 4));
        assertThat(fromC.actualAmount()).isEqualTo(120_000);
        assertThat(fromC.detail()).isEqualTo("merchantRequestId, occurredAt");
    }

    private ReconciliationIssue conflict(IssueStage stage, String sourceRef) {
        return issues.findByStageAndSourceRefAndIssueType(stage, sourceRef, IssueType.SOURCE_CONFLICT).orElseThrow();
    }

    @Test
    void conflictsOfDifferentSourceTypesAndColonIdsDoNotCollide() {
        String id = ":%".repeat(32);
        load(transactionFile(auth(id, 100)));
        long transactionFileId = load(transactionFile(auth(id, 200))).summary().importFileId();
        load(SourceType.ACQUISITIONS, DAY, acquisitionFile(acquisition(id, id, 100)));
        List<String> changed = Arrays.asList(id, "R2", "REFUND", "ORIGINAL-1", "100", "REJECTED", "CODE",
                DAY + "T03:00:00Z", DAY.toString(), "");
        long acquisitionFileId = load(SourceType.ACQUISITIONS, DAY, acquisitionFile(changed)).summary()
                .importFileId();

        assertThat(issues.count()).isEqualTo(2);
        conflict(IssueStage.AUTHORIZATION,
                SourceRef.of("SRC", "TRANSACTIONS", "A", "AUTH", id, transactionFileId, 3));
        assertThat(conflict(IssueStage.ACQUISITION,
                SourceRef.of("SRC", "ACQUISITIONS", "A", id, acquisitionFileId, 3)).detail())
                .isEqualTo("requestId, kind, status, rejectCode, acquiredAt, payoutGroupId");
        assertThat(acquisitions.findAllLoaded()).hasSize(1);
    }

    @Test
    void acquiredAtThatWouldBeStoredAsAnotherValueIsRejected() {
        // DB의 1582-10-15 이전 시각은 달력 변환으로 며칠 어긋나 저장된다
        for (String time : new String[] {"0001-01-01T00:00:00Z", "1000-01-01T00:00:00Z",
                "1582-10-14T23:59:59.999999Z"}) {
            List<String> row = acquisition("X-OLD", "ACQ-1", 100);
            row.set(7, time);

            assertThatThrownBy(() -> load(SourceType.ACQUISITIONS, DAY, acquisitionFile(row))).as(time)
                    .isInstanceOfSatisfying(SourceFileRejectedException.class,
                            e -> assertThat(e.reason()).isEqualTo(RejectReason.MALFORMED_ROW));
        }
        assertThat(statuses()).containsOnly("REJECTED");

        List<String> first = acquisition("X-FIRST", "ACQ-2", 100);
        first.set(7, "1582-10-15T00:00:00Z");
        List<String> last = acquisition("X-LAST", "ACQ-3", 100);
        last.set(7, "9999-12-31T23:59:59.999999999Z");
        assertThat(load(SourceType.ACQUISITIONS, DAY, acquisitionFile(first, last)).summary().status())
                .isEqualTo(ImportFileStatus.LOADED);

        assertThat(jdbcTemplate.queryForList(
                "SELECT CAST(acquired_at AS CHAR) FROM acquisition_record ORDER BY id", String.class))
                .containsExactly("1582-10-15 00:00:00.000000", "9999-12-31 23:59:59.999999");
    }

    @Test
    void hourTwentyFourIsRejectedAndDoesNotBlockLaterFiles() {
        // 9999-12-31T24:00:00Z는 10000년 1월 1일로 해석돼 DB에 저장할 수 없다
        List<String> row = acquisition("X-24", "ACQ-1", 100);
        row.set(7, "9999-12-31T24:00:00Z");

        assertThatThrownBy(() -> load(SourceType.ACQUISITIONS, DAY, acquisitionFile(row)))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.MALFORMED_ROW));
        assertThat(statuses()).containsExactly("REJECTED");
        assertThat(count("SELECT COUNT(*) FROM acquisition_record")).isZero();

        assertThat(load(SourceType.ACQUISITIONS, DAY, acquisitionFile(acquisition("X-NEXT", "ACQ-1", 100)))
                .summary().status()).isEqualTo(ImportFileStatus.LOADED);
        assertThat(statuses()).containsExactly("REJECTED", "LOADED");
    }

    @Test
    void rejectedFileLeavesRejectedRowAndNoRecords() {
        byte[] truncated = new String(transactionFile(auth("T1", 100)), StandardCharsets.UTF_8)
                .replace("TRAILER,1,100\n", "").getBytes(StandardCharsets.UTF_8);

        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> load(truncated))
                    .isInstanceOfSatisfying(SourceFileRejectedException.class,
                            e -> assertThat(e.reason()).isEqualTo(RejectReason.TRAILER_MISSING));
        }

        assertThat(statuses()).containsExactly("REJECTED");
        assertThat(jdbcTemplate.queryForObject("SELECT reject_reason FROM import_file", String.class))
                .isEqualTo("TRAILER_MISSING");
        assertThat(files.findContentById(files.findAll().getFirst().id())).isEqualTo(truncated);
        assertThat(transactions.count()).isZero();
    }

    @Test
    void changedFileOfSameDayInsertsOnlyNewRows() {
        load(transactionFile(auth("T1", 100), auth("T2", 200)));

        Imported changed = load(transactionFile(auth("T1", 100), auth("T2", 200), auth("T3", 300)));

        assertThat(statuses()).containsExactly("LOADED", "LOADED");
        assertThat(changed.counts()).isEqualTo(counts(1, 1, 2, 0));
        assertThat(transactions.count()).isEqualTo(3);
        assertThat(issues.count()).isZero();
    }

    private List<String> completenesses() {
        return jdbcTemplate.queryForList("SELECT completeness FROM import_file ORDER BY id", String.class);
    }

    @Test
    void completenessIsStoredAndRejectedFileHasNone() {
        load(SourceType.ACQUISITIONS, DAY,
                acquisitionFile(Completeness.PARTIAL, acquisition("E1", "ACQ-1", 100)));
        load(SourceType.ACQUISITIONS, DAY, acquisitionFile(acquisition("E2", "ACQ-2", 100)));
        // 4a 형식(머리행 네 항목)
        byte[] old = new String(acquisitionFile(), StandardCharsets.UTF_8).replace(",FINAL\n", "\n")
                .getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> load(SourceType.ACQUISITIONS, DAY, old))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.HEADER_MISMATCH));

        assertThat(statuses()).containsExactly("LOADED", "LOADED", "REJECTED");
        assertThat(completenesses()).containsExactly("PARTIAL", "FINAL", null);
        assertThat(files.findAll()).extracting(ImportFile::completeness)
                .containsExactlyInAnyOrder(Completeness.PARTIAL, Completeness.FINAL, null);
    }

    @Test
    void partialThenFinalOfSameRowsAreTwoFilesAndNoNewRecords() {
        load(SourceType.ACQUISITIONS, DAY,
                acquisitionFile(Completeness.PARTIAL, acquisition("E1", "ACQ-1", 100)));

        Imported last = load(SourceType.ACQUISITIONS, DAY, acquisitionFile(acquisition("E1", "ACQ-1", 100)));

        assertThat(completenesses()).containsExactly("PARTIAL", "FINAL");
        assertThat(last.counts()).isEqualTo(counts(1, 0, 1, 0));
        assertThat(acquisitions.count()).isEqualTo(1);
        assertThat(issues.count()).isZero();
    }

    @Test
    void laterFinalWithExtraRowInsertsOnlyThatRow() {
        load(SourceType.ACQUISITIONS, DAY, acquisitionFile(acquisition("E1", "ACQ-1", 100)));

        Imported later = load(SourceType.ACQUISITIONS, DAY,
                acquisitionFile(acquisition("E1", "ACQ-1", 100), acquisition("E2", "ACQ-2", 200)));

        assertThat(completenesses()).containsExactly("FINAL", "FINAL");
        assertThat(later.counts()).isEqualTo(counts(1, 1, 1, 0));
        assertThat(acquisitions.count()).isEqualTo(2);
    }

    @Test
    void finalAfterPartialWithNewAcceptanceInsertsOnlyNewAcquisitionRows() {
        load(SourceType.ACQUISITIONS, DAY,
                acquisitionFile(Completeness.PARTIAL, acquisition("E1", "ACQ-1", 100)));

        Imported later = load(SourceType.ACQUISITIONS, DAY,
                acquisitionFile(acquisition("E1", "ACQ-1", 100), acquisition("E2", "ACQ-2", 200)));

        assertThat(later.summary().inserted()).isEqualTo(1);
        assertThat(later.summary().duplicates()).isEqualTo(1);
        assertThat(later.summary().conflicts()).isZero();
        assertThat(count("SELECT COUNT(*) FROM import_file")).isEqualTo(2);
    }

    @Test
    void finalOmittingEarlierRowKeepsTheRecord() {
        load(SourceType.ACQUISITIONS, DAY, acquisitionFile(Completeness.PARTIAL, acquisition("E1", "ACQ-1", 100),
                acquisition("E2", "ACQ-2", 200)));

        load(SourceType.ACQUISITIONS, DAY, acquisitionFile(acquisition("E1", "ACQ-1", 100)));

        assertThat(acquisitions.findAllLoaded()).extracting(AcquisitionRecord::externalAcquisitionId)
                .containsExactlyInAnyOrder("E1", "E2");
        assertThat(issues.count()).isZero();
    }

    @Test
    void differingOriginalOrGroupIsConflict() {
        load(SourceType.ACQUISITIONS, DAY, acquisitionFile(acquisition("E1", "ACQ-1", 100)));
        assertThat(acquisitions.findAll()).singleElement()
                .extracting(AcquisitionRecord::originalExtTxId, AcquisitionRecord::payoutGroupId)
                .containsExactly("ORIGINAL-1", "G-" + DAY);
        List<String> original = acquisition("E1", "ACQ-1", 100);
        original.set(3, "ORIGINAL-2");
        List<String> group = acquisition("E1", "ACQ-1", 100);
        group.set(9, "G-OTHER");

        long originalFileId = load(SourceType.ACQUISITIONS, DAY, acquisitionFile(original)).summary()
                .importFileId();
        long groupFileId = load(SourceType.ACQUISITIONS, DAY, acquisitionFile(group)).summary().importFileId();

        assertThat(conflict(IssueStage.ACQUISITION,
                SourceRef.of("SRC", "ACQUISITIONS", "A", "E1", originalFileId, 3)).detail())
                .isEqualTo("originalExtTxId");
        assertThat(conflict(IssueStage.ACQUISITION,
                SourceRef.of("SRC", "ACQUISITIONS", "A", "E1", groupFileId, 3)).detail())
                .isEqualTo("payoutGroupId");
        assertThat(acquisitions.count()).isEqualTo(1);
    }

    @Test
    void caseDifferentIdsAreDifferentRecords() {
        Imported imported = load(transactionFile(auth("tx-a", 100), auth("TX-A", 200)));

        assertThat(imported.summary().inserted()).isEqualTo(2);
        assertThat(loadedExtTxIds()).containsExactlyInAnyOrder("tx-a", "TX-A");
    }

    @Test
    void specialCharacterRequestIdRoundTripsFromMock() {
        String requestId = "R,\"1\"\n:%끝";
        assertThat(mockGateway.authorizeStatus(requestId, 10_000, "mock-approve", testTime.now())).isEqualTo(200);
        testTime.advance(Duration.ofDays(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        SettlementFileResult downloaded = settlementGateway.download("A", "transactions", DAY, 1_000_000);

        Imported imported = load(((SettlementFileResult.Downloaded) downloaded).content());

        assertThat(imported.summary().inserted()).isEqualTo(1);
        assertThat(transactions.findAllLoaded()).singleElement()
                .extracting(ProviderTransactionRecord::merchantRequestId).isEqualTo(requestId);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void acquisitionResultBeforeFirstSubmitIsFlagged() {
        insertRequest("CREATED-0", paidPayment("O-1"), "CREATED", 0);
        insertRequest("NETTED-0", paidPayment("O-2"), "NETTED", 0);
        insertRequest("SENT-1", paidPayment("O-3"), "CREATED", 1);
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        load(SourceType.ACQUISITIONS, DAY, acquisitionFile(acquisition("E1", "NONE", 100),
                acquisition("E2", "CREATED-0", 100), acquisition("E3", "NETTED-0", 100),
                acquisition("E4", "SENT-1", 100)));

        assertThat(jdbcTemplate.queryForList(
                "SELECT preceded_submission FROM acquisition_record ORDER BY external_acquisition_id", Boolean.class))
                .containsExactly(true, true, true, false);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    private void insertRequest(String requestId, long paymentId, String status, int submitCount) {
        long entryId = count("""
                SELECT e.id FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ?""", paymentId);
        LocalDateTime now = LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
        jdbcTemplate.update("""
                INSERT INTO acquisition_request (request_id, payment_entry_id, kind, provider, merchant_id, amount,
                    status, business_date, submit_count, version, created_at, updated_at)
                VALUES (?, ?, 'PURCHASE', 'A', 'M001', 100, ?, ?, ?, 0, ?, ?)""",
                requestId, entryId, status, DAY, submitCount, now, now);
    }

    @Test
    void lostRunStopsLoading() {
        TransactionTemplate separateTx = new TransactionTemplate(transactionManager);
        separateTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // 첫 청크 뒤에 다른 쪽이 이 실행을 중단 처리한다
        doAnswer(invocation -> {
            separateTx.executeWithoutResult(status -> runs.findAll().forEach(
                    run -> runs.findForUpdateById(run.id()).orElseThrow().abandon(testTime.now())));
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), eq(0));

        assertThatThrownBy(() -> load(transactionFile(auth("T1", 100), auth("T2", 200), auth("T3", 300))))
                .isInstanceOf(RunLostException.class);

        assertThat(transactions.count()).isEqualTo(2);
        assertThat(statuses()).containsExactly("LOADING");
    }

    private static List<String> payout(String groupId, long netAmount) {
        return Arrays.asList(groupId, "M001", DAY.plusDays(2).toString(), Long.toString(netAmount), "0", "KRW",
                "SCHEDULED");
    }

    @SafeVarargs
    private static byte[] payoutFile(List<String>... rows) {
        CsvTamper csv = CsvTamper.of(("HEADER,PAYOUTS,A," + DAY + ",FINAL\n"
                + "payoutGroupId,merchantId,expectedDate,netAmount,feeAmount,currency,status\nTRAILER,0,0\n")
                .getBytes(StandardCharsets.UTF_8));
        for (List<String> row : rows) {
            csv.addRow(row);
        }
        return csv.build();
    }

    private Map<String, Object> fileRow(long id) {
        return jdbcTemplate.queryForMap("SELECT * FROM import_file WHERE id = ?", id);
    }

    @Test
    void loadsPayoutsAndDeposits() {
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        Imported payout = load(SourceType.PAYOUTS, DAY,
                payoutFile(payout("G-1", 206_850), payout("G-2", -30_000), payout("G-3", 0)));
        Imported deposit = load(SourceType.DEPOSITS, DAY, DepositFile.of("BANK-001", DAY)
                .row("BT-1", "A:G-1", 100).row("BT-2", "A:G-1", 200).row("BT-3", "없는 참조", 300).build());

        for (Imported imported : List.of(payout, deposit)) {
            assertThat(imported.counts()).isEqualTo(counts(1, 3, 0, 0));
            assertThat(fileRow(imported.summary().importFileId()))
                    .containsEntry("row_count", 3).containsEntry("inserted_count", 3).containsEntry("status", "LOADED");
        }
        PayoutRecord record = payouts.findLoadedByKey("A", "G-2").orElseThrow();
        assertThat(record.netAmount()).isEqualTo(-30_000);
        assertThat(record.feeAmount().value()).isZero();
        assertThat(record.merchantId()).isEqualTo("M001");
        assertThat(record.businessDate()).isEqualTo(DAY);
        assertThat(record.expectedDate()).isEqualTo(DAY.plusDays(2));
        assertThat(record.currency()).isEqualTo("KRW");
        assertThat(record.status()).isEqualTo("SCHEDULED");
        assertThat(record.lineNo()).isEqualTo(4);
        assertThat(payouts.findLoadedByProviderAndBusinessDate("A", DAY))
                .extracting(PayoutRecord::payoutGroupId).containsExactly("G-1", "G-2", "G-3");
        assertThat(payouts.findLoadedByImportFileIds(List.of(payout.summary().importFileId()))).hasSize(3);
        assertThat(deposits.findLoadedByPayoutRef("A:G-1"))
                .extracting(DepositRecord::bankTransactionId).containsExactly("BT-1", "BT-2");
        DepositRecord bank = deposits.findLoadedByKey("BANK-001", "BT-3").orElseThrow();
        assertThat(bank.payoutRef()).isEqualTo("없는 참조");
        assertThat(bank.actualDate()).isEqualTo(DAY);
        assertThat(bank.amount().value()).isEqualTo(300);
        assertThat(deposits.findLoadedById(bank.id())).isPresent();
        assertThat(deposits.findLoadedByImportFileIds(List.of(deposit.summary().importFileId()))).hasSize(3);
        assertThat(issues.count()).isZero();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void duplicateDepositRowInOneFileIsOneRecord() {
        Imported imported = load(SourceType.DEPOSITS, DAY, DepositFile.of("BANK-001", DAY)
                .row("BT-1", "A:G-1", 100).row("BT-1", "A:G-1", 100).build());

        assertThat(imported.counts()).isEqualTo(counts(1, 1, 1, 0));
        assertThat(deposits.count()).isEqualTo(1);
        assertThat(issues.count()).isZero();
    }

    @Test
    void payoutConflictKeepsExistingWithSignedAmounts() {
        load(SourceType.PAYOUTS, DAY, payoutFile(payout("G-1", -30_000)));

        long fileId = load(SourceType.PAYOUTS, DAY, payoutFile(payout("G-1", 206_850))).summary().importFileId();

        assertThat(payouts.findAll()).singleElement().extracting(PayoutRecord::netAmount).isEqualTo(-30_000L);
        ReconciliationIssue issue = conflict(IssueStage.DEPOSIT,
                SourceRef.of("SRC", "PAYOUTS", "A", "G-1", fileId, 3));
        assertThat(issue.expectedAmount()).isEqualTo(-30_000);
        assertThat(issue.actualAmount()).isEqualTo(206_850);
        assertThat(issue.provider()).isEqualTo("A");
        assertThat(issue.businessDate()).isEqualTo(DAY);
        assertThat(issue.detail()).isNull();
        List<String> held = payout("G-1", -30_000);
        held.set(6, "HELD");
        long heldFileId = load(SourceType.PAYOUTS, DAY, payoutFile(held)).summary().importFileId();
        assertThat(conflict(IssueStage.DEPOSIT, SourceRef.of("SRC", "PAYOUTS", "A", "G-1", heldFileId, 3)).detail())
                .isEqualTo("status");
    }

    @Test
    void depositConflictHasNoProviderAndFileStillLoads() {
        String account = "a".repeat(32);
        load(SourceType.DEPOSITS, account, DAY, DepositFile.of(account, DAY).row("BT-1", "A:G-1", 100).build());

        Imported second = load(SourceType.DEPOSITS, account, DAY,
                DepositFile.of(account, DAY).row("BT-1", "A:G-1", 90).build());

        assertThat(second.summary().status()).isEqualTo(ImportFileStatus.LOADED);
        assertThat(second.counts()).isEqualTo(counts(1, 0, 0, 1));
        assertThat(deposits.findAll()).singleElement().extracting(record -> record.amount().value()).isEqualTo(100L);
        ReconciliationIssue issue = conflict(IssueStage.DEPOSIT,
                SourceRef.of("SRC", "DEPOSITS", account, "BT-1", second.summary().importFileId(), 3));
        assertThat(issue.provider()).isNull();
        assertThat(issue.expectedAmount()).isEqualTo(100);
        assertThat(issue.actualAmount()).isEqualTo(90);
    }

    @Test
    void sameBankTransactionOnAnotherDateIsConflict() {
        load(SourceType.DEPOSITS, PREVIOUS_DAY,
                DepositFile.of("BANK-001", PREVIOUS_DAY).row("BT-1", "A:G-1", 100).build());

        long fileId = load(SourceType.DEPOSITS, DAY, DepositFile.of("BANK-001", DAY).row("BT-1", "A:G-1", 100).build())
                .summary().importFileId();

        assertThat(deposits.findAll()).singleElement().extracting(DepositRecord::actualDate).isEqualTo(PREVIOUS_DAY);
        assertThat(conflict(IssueStage.DEPOSIT, SourceRef.of("SRC", "DEPOSITS", "BANK-001", "BT-1", fileId, 3))
                .detail()).isEqualTo("actualDate");
    }

    @Test
    void rejectedPayoutFileLeavesRejectedRowAndNoRecords() {
        List<String> other = payout("G-3", 300);
        other.set(1, "M002");

        assertThatThrownBy(() -> load(SourceType.PAYOUTS, DAY,
                payoutFile(payout("G-1", 100), payout("G-2", 200), other)))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.MERCHANT_MISMATCH));

        assertThat(statuses()).containsExactly("REJECTED");
        assertThat(completenesses()).containsExactly((String) null);
        assertThat(payouts.count()).isZero();
    }

    @Test
    void rejectedDepositFileLeavesRejectedRowAndNoRecords() {
        byte[] content = CsvTamper.of(DepositFile.of("BANK-001", DAY).row("BT-1", "A:G-1", 100).build())
                .addRow(List.of("BT-2", "A:G-1", PREVIOUS_DAY.toString(), "100")).build();

        assertThatThrownBy(() -> load(SourceType.DEPOSITS, DAY, content))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.ROW_OUT_OF_BUSINESS_DATE));

        assertThat(statuses()).containsExactly("REJECTED");
        assertThat(deposits.count()).isZero();
    }
    private void download(SourceType type, LocalDate businessDate, byte[] content) {
        JobType jobType = JobType.valueOf("IMPORT_" + type.name());
        runner.run(new JobRequest(jobType, businessDate, "A", "ops", "테스트"),
                context -> importer.importDownloaded(type, "A", businessDate, content, context));
    }

    /** 첫 청크를 커밋한 직후에 업로드를 끊어 LOADING 파일을 남기고 그 ID를 돌려준다. */
    private long interruptAfterFirstChunk(byte[] content, LocalDate businessDate) {
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> load(SourceType.TRANSACTIONS, businessDate, content))
                .isInstanceOf(IllegalStateException.class).hasMessage("중단");
        reset(hooks);
        return count("SELECT MAX(id) FROM import_file");
    }

    /** PREVIOUS_DAY의 다섯 행 파일. 첫 청크는 두 행이다. */
    private static byte[] stuckFile() {
        return transactionFile(PREVIOUS_DAY, auth("P1", 100, PREVIOUS_DAY), auth("P2", 200, PREVIOUS_DAY),
                auth("P3", 300, PREVIOUS_DAY), auth("P4", 400, PREVIOUS_DAY), auth("P5", 500, PREVIOUS_DAY));
    }

    private void rejectStuckFile() {
        SourceFileFixtures.rejectWhen(parser, SourceType.TRANSACTIONS, "A", PREVIOUS_DAY,
                RejectReason.MALFORMED_ROW);
    }

    private Object downloadedAt(long importFileId) {
        return SourceFileFixtures.row(jdbcTemplate, importFileId).get("downloaded_at");
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
    }

    private static void assertRejected(Throwable thrown, RejectReason reason, Long importFileId,
            LocalDate businessDate, FailureNote.Phase phase) {
        assertThat(thrown).isInstanceOfSatisfying(SourceFileRejectedException.class, e -> {
            assertThat(e.reason()).isEqualTo(reason);
            assertThat(e.importFileId()).isEqualTo(importFileId);
            assertThat(e.businessDate()).isEqualTo(businessDate);
            assertThat(e.phase()).isEqualTo(phase);
        });
    }

    @Test
    void downloadMarksNewLoadedFile() {
        download(SourceType.TRANSACTIONS, DAY, transactionFile(auth("T1", 100)));

        assertThat(statuses()).containsExactly("LOADED");
        assertThat(files.findAll()).singleElement().extracting(ImportFile::downloadedAt)
                .isEqualTo(testTime.now().truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void downloadMarksNewRejectedFileBeforeThrowing() {
        byte[] broken = {'x'};

        Throwable thrown = catchThrowable(() -> download(SourceType.TRANSACTIONS, DAY, broken));

        long id = count("SELECT id FROM import_file");
        assertRejected(thrown, RejectReason.HEADER_MISMATCH, id, DAY, FailureNote.Phase.LOAD);
        assertThat(statuses()).containsExactly("REJECTED");
        assertThat(downloadedAt(id)).isEqualTo(utcNow());
    }

    @Test
    void downloadOfKnownBytesMarksExistingRowWhateverItsStatus() {
        byte[] loaded = transactionFile(auth("T1", 100), auth("T2", 200));
        byte[] rejected = transactionFile(auth("T3", 300));
        long loadedId = load(loaded).summary().importFileId();
        SourceFileFixtures.rejectContent(parser, rejected, RejectReason.MALFORMED_ROW);
        assertThatThrownBy(() -> load(rejected)).isInstanceOf(SourceFileRejectedException.class);
        SourceFileFixtures.acceptAgain(parser);
        long rejectedId = count("SELECT MAX(id) FROM import_file");
        Map<String, Object> loadedRow = SourceFileFixtures.row(jdbcTemplate, loadedId);
        Map<String, Object> rejectedRow = SourceFileFixtures.row(jdbcTemplate, rejectedId);
        assertThat(loadedRow.get("downloaded_at")).isNull();
        assertThat(rejectedRow.get("downloaded_at")).isNull();
        testTime.advance(Duration.ofHours(1));

        download(SourceType.TRANSACTIONS, DAY, loaded);
        Throwable thrown = catchThrowable(() -> download(SourceType.TRANSACTIONS, DAY, rejected));

        // 저장해 둔 사유로 다시 거부한다
        assertRejected(thrown, RejectReason.MALFORMED_ROW, rejectedId, DAY, FailureNote.Phase.LOAD);
        loadedRow.put("downloaded_at", utcNow());
        rejectedRow.put("downloaded_at", utcNow());
        assertThat(SourceFileFixtures.row(jdbcTemplate, loadedId)).isEqualTo(loadedRow);
        assertThat(SourceFileFixtures.row(jdbcTemplate, rejectedId)).isEqualTo(rejectedRow);
        assertThat(SourceFileFixtures.recordCount(jdbcTemplate, loadedId)).isEqualTo(2);
        assertThat(SourceFileFixtures.recordCount(jdbcTemplate, rejectedId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM import_file")).isEqualTo(2);
    }

    @Test
    void downloadOfBytesStuckInLoadingIsMarkedEvenThoughPrecompletionIsRejected() {
        byte[] content = stuckFile();
        long id = interruptAfterFirstChunk(content, PREVIOUS_DAY);
        rejectStuckFile();

        Throwable thrown = catchThrowable(() -> download(SourceType.TRANSACTIONS, PREVIOUS_DAY, content));

        assertRejected(thrown, RejectReason.MALFORMED_ROW, id, PREVIOUS_DAY, FailureNote.Phase.PRECOMPLETION);
        assertThat(SourceFileFixtures.row(jdbcTemplate, id))
                .containsEntry("status", "LOADING")
                .containsEntry("reject_reason", "MALFORMED_ROW")
                .containsEntry("downloaded_at", utcNow());
    }

    @Test
    void uploadNeverMarksDownloaded() {
        byte[] content = transactionFile(auth("T1", 100));
        load(content);
        load(content);
        assertThatThrownBy(() -> load(new byte[] {'x'})).isInstanceOf(SourceFileRejectedException.class);

        assertThat(jdbcTemplate.queryForList("SELECT downloaded_at FROM import_file", LocalDateTime.class))
                .containsExactly(null, null);
    }

    @Test
    void rejectedPrecompletionWritesReasonOnLoadingRowAndKeepsItsRecords() {
        byte[] content = stuckFile();
        long id = interruptAfterFirstChunk(content, PREVIOUS_DAY);
        rejectStuckFile();

        Throwable thrown = catchThrowable(() -> load(transactionFile(auth("T1", 100))));

        assertRejected(thrown, RejectReason.MALFORMED_ROW, id, PREVIOUS_DAY, FailureNote.Phase.PRECOMPLETION);
        assertThat(SourceFileFixtures.row(jdbcTemplate, id))
                .containsEntry("status", "LOADING")
                .containsEntry("reject_reason", "MALFORMED_ROW");
        assertThat(SourceFileFixtures.recordCount(jdbcTemplate, id)).isEqualTo(2);
        assertThat(SourceFileFixtures.content(jdbcTemplate, id)).isEqualTo(content);
        assertThat(statuses()).containsExactly("LOADING");
    }

    @Test
    void successfulPrecompletionClearsTheReason() {
        long id = interruptAfterFirstChunk(stuckFile(), PREVIOUS_DAY);
        rejectStuckFile();
        byte[] next = transactionFile(auth("T1", 100));
        assertThatThrownBy(() -> load(next)).isInstanceOf(SourceFileRejectedException.class);
        SourceFileFixtures.acceptAgain(parser);

        load(next);

        assertThat(statuses()).containsExactly("LOADED", "LOADED");
        assertThat(SourceFileFixtures.row(jdbcTemplate, id).get("reject_reason")).isNull();
        assertThat(SourceFileFixtures.recordCount(jdbcTemplate, id)).isEqualTo(5);
    }

    @Test
    void rejectAndReopenGuardStatusAndReason() {
        load(SourceType.TRANSACTIONS, DAY, transactionFile(auth("T1", 100)));
        ImportFile loaded = files.findAll().getFirst();

        assertThatThrownBy(() -> loaded.reject("MALFORMED_ROW")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> loaded.reopenForLoad(Completeness.FINAL, 1))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> loaded.changeRejectReason("MALFORMED_ROW"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> loaded.reject(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> loaded.changeRejectReason(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
