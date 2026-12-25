package com.paymentlab.settlement.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.RejectReason;
import com.paymentlab.settlement.application.RunLostException;
import com.paymentlab.settlement.application.SettlementCloseInProgressException;
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.application.SettlementJobRunningException;
import com.paymentlab.settlement.application.SettlementSourceUnavailableException;
import com.paymentlab.settlement.application.SourceFileAlreadyLoadedException;
import com.paymentlab.settlement.application.SourceFileNotFoundException;
import com.paymentlab.settlement.application.SourceFileParser;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.settlement.domain.ImportFileStatus;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.SourceFileFixtures;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 원천 파일 적재 작업(IMPORT_*): 두 영업일 내려받기, 실패 처리, 배타를 검증한다. */
// 거래 몇 건이면 상한을 넘도록 작게 둔다. 1건짜리 파일은 통과한다
// 청크를 1행으로 둬 첫 행만 커밋된 중단 파일을 만든다
@TestPropertySource(properties = {"settlement.import.max-file-bytes=600B", "settlement.import.chunk-size=1"})
class ImportSourceFileJobTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);

    @Autowired
    ImportSourceFileJob job;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    ReconcileJob reconcileJob;
    @MockitoSpyBean
    SettlementGateway settlementGateway;
    @MockitoSpyBean
    SettlementHooks hooks;
    @MockitoSpyBean
    SourceFileParser parser;

    private JobRunSummary run(JobType type, LocalDate businessDate, String provider) {
        return job.run(type, businessDate, provider, "ops", "테스트");
    }

    private JobRunSummary runTransactions(LocalDate businessDate) {
        return run(JobType.IMPORT_TRANSACTIONS, businessDate, "A");
    }

    private void authorize(String requestId) {
        assertThat(mockGateway.authorizeStatus(requestId, 10_000, "mock-approve", testTime.now())).isEqualTo(200);
    }

    /** DAY와 NEXT_DAY에 승인을 한 건씩 남기고 두 영업일이 끝난 시각으로 옮긴다. */
    private void authorizeOnTwoDays() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        authorize("R-2");
        testTime.advance(Duration.ofDays(1));
    }

    private static Map<String, Long> counts(long files, long inserted) {
        return Map.of("files", files, "inserted", inserted, "duplicates", 0L, "conflicts", 0L);
    }

    private long count(String sql) {
        return jdbcTemplate.queryForObject(sql, Long.class);
    }

    private long fileId(LocalDate businessDate) {
        return count("SELECT id FROM import_file WHERE business_date = '" + businessDate + "'");
    }

    private List<LocalDate> loadedDates() {
        return jdbcTemplate.queryForList(
                "SELECT business_date FROM import_file WHERE status = 'LOADED' ORDER BY id", LocalDate.class);
    }

    private String lastRun(String column) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM settlement_job_run ORDER BY id DESC LIMIT 1", String.class);
    }

    @Test
    void jobDownloadsPreviousDayAndRequestedDay() {
        authorizeOnTwoDays();
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        JobRunSummary first = runTransactions(NEXT_DAY);

        assertThat(first.status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(first.jobType()).isEqualTo(JobType.IMPORT_TRANSACTIONS);
        assertThat(first.scope()).isEqualTo("A");
        assertThat(first.counts()).isEqualTo(counts(2, 2));
        assertThat(loadedDates()).containsExactly(DAY, NEXT_DAY);

        testTime.advance(Duration.ofDays(1));
        JobRunSummary second = runTransactions(NEXT_DAY.plusDays(1));

        // D−1 파일은 이미 적재했으므로 늘지 않고 저장된 건수를 다시 보고한다
        assertThat(second.counts()).isEqualTo(counts(2, 1));
        assertThat(loadedDates()).containsExactly(DAY, NEXT_DAY, NEXT_DAY.plusDays(1));
        assertThat(count("SELECT COUNT(*) FROM provider_transaction_record")).isEqualTo(2);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void jobImportsAcquisitionResultsFromMock() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        runTransactions(DAY);
        String extTxId = jdbcTemplate.queryForObject("SELECT ext_tx_id FROM provider_transaction_record", String.class);
        assertThat(mockGateway.submitAcquisition("ACQ-1", "PURCHASE", extTxId, null, 10_000, "M001", DAY))
                .isEqualTo(200);
        testTime.advance(Duration.ofDays(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        JobRunSummary summary = run(JobType.IMPORT_ACQUISITIONS, NEXT_DAY, "A");

        assertThat(summary.counts()).isEqualTo(counts(2, 1));
        assertThat(jdbcTemplate.queryForObject("SELECT request_id FROM acquisition_record", String.class))
                .isEqualTo("ACQ-1");
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void downloadFailureFailsJobButKeepsLoadedFileAndCounts() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        // Mock만 NEXT_DAY에 머물러 NEXT_DAY 파일은 409다
        testTime.advance(Duration.ofDays(1));
        mockGateway.setClock(testTime.now().minus(Duration.ofDays(1)));

        assertThatThrownBy(() -> runTransactions(NEXT_DAY))
                .isInstanceOf(SettlementSourceUnavailableException.class);

        assertThat(loadedDates()).containsExactly(DAY);
        assertThat(count("SELECT COUNT(*) FROM import_file")).isEqualTo(1);
        assertThat(lastRun("status")).isEqualTo("FAILED");
        assertThat(lastRun("summary")).contains("\"files\":1", "\"inserted\":1", "\"duplicates\":0",
                "\"conflicts\":0");
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void failureOfPreviousDayStillLoadsRequestedDay() {
        authorizeOnTwoDays();
        doReturn(new SettlementFileResult.Unavailable("HTTP_STATUS")).when(settlementGateway)
                .download(anyString(), anyString(), eq(DAY), anyLong());

        assertThatThrownBy(() -> runTransactions(NEXT_DAY))
                .isInstanceOf(SettlementSourceUnavailableException.class);

        assertThat(loadedDates()).containsExactly(NEXT_DAY);
        assertThat(lastRun("status")).isEqualTo("FAILED");
    }

    @Test
    void rejectedPreviousDayStillLoadsRequestedDayAndReportsFirstFailure() {
        authorizeOnTwoDays();
        doReturn(new SettlementFileResult.Downloaded(new byte[] {'x'})).when(settlementGateway)
                .download(anyString(), anyString(), eq(DAY), anyLong());

        assertThatThrownBy(() -> runTransactions(NEXT_DAY))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.HEADER_MISMATCH));

        assertThat(loadedDates()).containsExactly(NEXT_DAY);
        assertThat(lastRun("summary")).contains("\"files\":1");
    }

    @Test
    void oversizedDownloadIsRejectedWithoutImportFile() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        for (int i = 0; i < 10; i++) {
            authorize("BIG-" + i);
        }
        testTime.advance(Duration.ofDays(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);

        assertThatThrownBy(() -> runTransactions(NEXT_DAY))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.TOO_LARGE));

        assertThat(loadedDates()).containsExactly(DAY);
        assertThat(count("SELECT COUNT(*) FROM import_file")).isEqualTo(1);
        assertThat(lastRun("status")).isEqualTo("FAILED");
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void bothFailedDatesAreNotedWhileTheFirstFailureDecidesTheCode() {
        testTime.advance(Duration.ofDays(2));
        SettlementFileResult unavailable = new SettlementFileResult.Unavailable("HTTP_STATUS");
        SettlementFileResult broken = new SettlementFileResult.Downloaded(new byte[] {'x'});
        doReturn(unavailable).when(settlementGateway).download(anyString(), anyString(), eq(DAY), anyLong());
        doReturn(broken).when(settlementGateway).download(anyString(), anyString(), eq(NEXT_DAY), anyLong());

        assertThatThrownBy(() -> runTransactions(NEXT_DAY))
                .isInstanceOf(SettlementSourceUnavailableException.class);

        assertThat(lastRun("failure_code")).isEqualTo("SETTLEMENT_SOURCE_UNAVAILABLE");
        assertThat(lastRun("failure_detail"))
                .isEqualTo("date=2026-12-16 reason=HTTP_STATUS;date=2026-12-17 reason=HEADER_MISMATCH file="
                        + fileId(NEXT_DAY));

        // 반대 순서
        doReturn(broken).when(settlementGateway).download(anyString(), anyString(), eq(DAY), anyLong());
        doReturn(unavailable).when(settlementGateway).download(anyString(), anyString(), eq(NEXT_DAY), anyLong());

        assertThatThrownBy(() -> runTransactions(NEXT_DAY)).isInstanceOf(SourceFileRejectedException.class);

        assertThat(lastRun("failure_code")).isEqualTo("SOURCE_FILE_REJECTED");
        assertThat(lastRun("failure_detail"))
                .isEqualTo("date=2026-12-16 reason=HEADER_MISMATCH file=" + fileId(DAY)
                        + ";date=2026-12-17 reason=HTTP_STATUS");
    }

    @Test
    void tooLargeDownloadNotesReasonWithoutFile() {
        testTime.advance(Duration.ofDays(2));
        doReturn(new SettlementFileResult.TooLarge()).when(settlementGateway)
                .download(anyString(), anyString(), any(), anyLong());

        assertThatThrownBy(() -> runTransactions(NEXT_DAY)).isInstanceOf(SourceFileRejectedException.class);

        assertThat(lastRun("failure_code")).isEqualTo("SOURCE_FILE_REJECTED");
        assertThat(lastRun("failure_detail"))
                .isEqualTo("date=2026-12-16 reason=TOO_LARGE;date=2026-12-17 reason=TOO_LARGE");
        assertThat(count("SELECT COUNT(*) FROM import_file")).isZero();
    }

    @Test
    void rejectedUploadNotesItsBusinessDate() {
        testTime.advance(Duration.ofDays(1));

        assertThatThrownBy(() -> job.upload(SourceType.TRANSACTIONS, "A", DAY, new byte[] {'x'}, "ops", "테스트"))
                .isInstanceOf(SourceFileRejectedException.class);

        assertThat(lastRun("failure_code")).isEqualTo("SOURCE_FILE_REJECTED");
        assertThat(lastRun("failure_detail"))
                .isEqualTo("date=2026-12-16 reason=HEADER_MISMATCH file=" + fileId(DAY));
    }

    @Test
    void uploadRecordsSameJobTypeAndRejectsOversizedBeforeRun() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        byte[] file = mockGateway.settlementFile("transactions", DAY);

        JobRunSummary summary = job.upload(SourceType.TRANSACTIONS, "A", DAY, file, "ops", "테스트");

        assertThat(summary.jobType()).isEqualTo(JobType.IMPORT_TRANSACTIONS);
        assertThat(summary.scope()).isEqualTo("A");
        assertThat(summary.counts()).isEqualTo(counts(1, 1));
        assertThatThrownBy(() -> job.upload(SourceType.TRANSACTIONS, "A", DAY, new byte[601], "ops", "테스트"))
                .isInstanceOfSatisfying(SourceFileRejectedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RejectReason.TOO_LARGE));
        assertThat(count("SELECT COUNT(*) FROM settlement_job_run")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM import_file")).isEqualTo(1);
    }

    @Test
    void sameSourceImportsAreExclusiveAcrossDates() {
        authorizeOnTwoDays();
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        AtomicBoolean checked = new AtomicBoolean();
        doAnswer(invocation -> {
            if (checked.compareAndSet(false, true)) {
                assertThatThrownBy(() -> runTransactions(DAY)).isInstanceOf(SettlementJobRunningException.class);
                assertThatThrownBy(() -> runTransactions(NEXT_DAY.plusDays(1)))
                        .isInstanceOf(SettlementJobRunningException.class);
                // 다른 결제사와 다른 파일 종류는 함께 돌 수 있다
                assertThat(run(JobType.IMPORT_TRANSACTIONS, NEXT_DAY, "B").status())
                        .isEqualTo(JobRunStatus.SUCCEEDED);
                assertThat(run(JobType.IMPORT_ACQUISITIONS, NEXT_DAY, "A").status())
                        .isEqualTo(JobRunStatus.SUCCEEDED);
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());

        runTransactions(NEXT_DAY);

        assertThat(checked).isTrue();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    /** DAY의 승인 한 건을 Mock에 직접 청구해 DAY의 지급 그룹을 만든다. 시각은 DAY의 다음 날이 된다. */
    private void acquireOnDay() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        runTransactions(DAY);
        String extTxId = jdbcTemplate.queryForObject("SELECT ext_tx_id FROM provider_transaction_record", String.class);
        assertThat(mockGateway.submitAcquisition("ACQ-1", "PURCHASE", extTxId, null, 10_000, "M001", DAY))
                .isEqualTo(200);
    }

    private List<LocalDate> payoutFileDates() {
        return jdbcTemplate.queryForList(
                "SELECT business_date FROM import_file WHERE source_type = 'PAYOUTS' AND status = 'LOADED' ORDER BY id",
                LocalDate.class);
    }

    @Test
    void importPayoutsDownloadsPreviousDayAndRequestedDayAndClosesMock() {
        acquireOnDay();
        testTime.advance(Duration.ofDays(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        assertThat(mockGateway.stats().closedThrough()).isNull();

        JobRunSummary summary = run(JobType.IMPORT_PAYOUTS, NEXT_DAY, "A");

        assertThat(summary.jobType()).isEqualTo(JobType.IMPORT_PAYOUTS);
        assertThat(summary.counts()).isEqualTo(counts(2, 1));
        assertThat(payoutFileDates()).containsExactly(DAY, NEXT_DAY);
        assertThat(mockGateway.stats().closedThrough()).isEqualTo(NEXT_DAY);
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void skippedDayIsLoadedByNextRun() {
        acquireOnDay();
        testTime.advance(Duration.ofDays(1));

        // IMPORT_PAYOUTS(DAY)를 거르고 다음 날 것만 돌린다
        run(JobType.IMPORT_PAYOUTS, NEXT_DAY, "A");

        assertThat(jdbcTemplate.queryForList("SELECT business_date FROM payout_record", LocalDate.class))
                .containsExactly(DAY);
    }

    @Test
    void runThatLostOwnershipDoesNotDownloadNextDay() {
        acquireOnDay();
        testTime.advance(Duration.ofDays(1));
        LedgerSnapshot before = LedgerSnapshot.take(jdbcTemplate);
        // D−1 내려받기 도중 lease를 잃고, 그 내려받기는 실패해 반복문이 D로 넘어간다
        doAnswer(invocation -> {
            jdbcTemplate.update("UPDATE settlement_job_run SET status = 'ABANDONED' WHERE status = 'RUNNING'");
            return new SettlementFileResult.Unavailable("HTTP_STATUS");
        }).when(settlementGateway).download(anyString(), anyString(), eq(DAY), anyLong());

        assertThatThrownBy(() -> run(JobType.IMPORT_PAYOUTS, NEXT_DAY, "A")).isInstanceOf(RunLostException.class);

        // 지급 예정 내려받기는 영업일을 닫는다. 소유를 잃은 실행은 D를 요청하지 않아야 한다
        verify(settlementGateway, never()).download(anyString(), anyString(), eq(NEXT_DAY), anyLong());
        assertThat(mockGateway.stats().closedThrough()).isNull();
        LedgerSnapshot.take(jdbcTemplate).assertUnchangedSince(before);
    }

    @Test
    void importDepositsJobIsNotRunnable() {
        testTime.advance(Duration.ofDays(1));

        assertThatThrownBy(() -> run(JobType.IMPORT_DEPOSITS, DAY, "BANK-001"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(count("SELECT COUNT(*) FROM settlement_job_run")).isZero();
    }

    @Test
    void samePayoutSourceIsExclusive() {
        acquireOnDay();
        testTime.advance(Duration.ofDays(1));
        byte[] deposit = DepositFile.of("BANK-001", DAY).row("BT-1", "A:G-1", 100).build();
        AtomicBoolean checked = new AtomicBoolean();
        doAnswer(invocation -> {
            if (checked.compareAndSet(false, true)) {
                assertThatThrownBy(() -> run(JobType.IMPORT_PAYOUTS, NEXT_DAY, "A"))
                        .isInstanceOf(SettlementJobRunningException.class);
                assertThat(run(JobType.IMPORT_PAYOUTS, NEXT_DAY, "B").status()).isEqualTo(JobRunStatus.SUCCEEDED);
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());

        run(JobType.IMPORT_PAYOUTS, NEXT_DAY, "A");

        assertThat(checked).isTrue();
        // 대사가 도는 동안에는 입금 업로드도 시작하지 못한다
        runner.run(new JobRequest(JobType.RECONCILE, DAY, "*", "ops", "테스트"), context ->
                assertThatThrownBy(() -> job.upload(SourceType.DEPOSITS, "BANK-001", DAY, deposit, "ops", "테스트"))
                        .isInstanceOf(SettlementJobRunningException.class));
        assertThat(job.upload(SourceType.DEPOSITS, "BANK-001", DAY, deposit, "ops", "테스트").jobType())
                .isEqualTo(JobType.IMPORT_DEPOSITS);
    }
    @Test
    void failureDetailCarriesFileIdAndPrecompletionPhase() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        byte[] stuck = mockGateway.settlementFile("transactions", DAY);
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> job.upload(SourceType.TRANSACTIONS, "A", DAY, stuck, "ops", "테스트"))
                .hasMessage("중단");
        reset(hooks);
        long stuckId = fileId(DAY);
        testTime.advance(Duration.ofDays(3));
        LocalDate requested = DAY.plusDays(3);
        SourceFileFixtures.rejectWhen(parser, SourceType.TRANSACTIONS, "A", DAY, RejectReason.MALFORMED_ROW);

        assertThatThrownBy(() -> runTransactions(requested)).isInstanceOf(SourceFileRejectedException.class);

        // 두 영업일의 내려받기가 같은 중단 파일에서 막혀도 한 번만 적는다
        assertThat(lastRun("failure_code")).isEqualTo("SOURCE_FILE_REJECTED");
        assertThat(lastRun("failure_detail"))
                .isEqualTo("date=2026-12-16 reason=MALFORMED_ROW file=" + stuckId + " phase=PRECOMPLETION");

        SourceFileFixtures.acceptAgain(parser);
        doReturn(new SettlementFileResult.Downloaded(new byte[] {'x'})).when(settlementGateway)
                .download(anyString(), anyString(), eq(requested), anyLong());

        assertThatThrownBy(() -> runTransactions(requested)).isInstanceOf(SourceFileRejectedException.class);

        assertThat(lastRun("failure_detail"))
                .isEqualTo("date=2026-12-19 reason=HEADER_MISMATCH file=" + fileId(requested));
    }

    @Test
    void downloadJobMarksBothDatesAndUploadJobMarksNone() {
        authorizeOnTwoDays();
        job.upload(SourceType.TRANSACTIONS, "A", DAY, mockGateway.settlementFile("transactions", DAY), "ops",
                "테스트");
        assertThat(count("SELECT COUNT(downloaded_at) FROM import_file")).isZero();

        runTransactions(NEXT_DAY);

        assertThat(jdbcTemplate.queryForList(
                "SELECT business_date FROM import_file WHERE downloaded_at IS NOT NULL ORDER BY business_date",
                LocalDate.class)).containsExactly(DAY, NEXT_DAY);
        assertThat(count("SELECT COUNT(*) FROM import_file")).isEqualTo(2);
    }

    // ---- 재검증 ----

    private static final String BANK = "BANK-001";

    /** 같은 계좌·같은 영업일의 입금 파일. 행의 내용은 거래 ID가 같으면 같다. */
    private static byte[] deposits(String... bankTransactionIds) {
        DepositFile file = DepositFile.of(BANK, DAY);
        for (String id : bankTransactionIds) {
            file.row(id, "A:G-1", 100);
        }
        return file.build();
    }

    private void uploadDeposits(byte[] content) {
        job.upload(SourceType.DEPOSITS, BANK, DAY, content, "ops", "테스트");
    }

    private long lastFileId() {
        return count("SELECT MAX(id) FROM import_file");
    }

    /** 지금의 규칙으로는 통과하지만 올릴 때는 거부돼 REJECTED로 남은 파일. 파서의 스텁을 모두 지운다. */
    private long rejectedDeposits(byte[] content) {
        SourceFileFixtures.rejectContent(parser, content, RejectReason.MALFORMED_ROW);
        assertThatThrownBy(() -> uploadDeposits(content)).isInstanceOf(SourceFileRejectedException.class);
        SourceFileFixtures.acceptAgain(parser);
        return lastFileId();
    }

    /** 첫 청크를 커밋한 직후에 끊겨 LOADING으로 남은 파일. */
    private long stuckDeposits(byte[] content) {
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
        assertThatThrownBy(() -> uploadDeposits(content)).hasMessage("중단");
        reset(hooks);
        return lastFileId();
    }

    private ImportSourceFileJob.Revalidated revalidate(long importFileId) {
        return job.revalidate(importFileId, "ops", "재검증");
    }

    private Map<String, Object> fileRow(long importFileId) {
        return SourceFileFixtures.row(jdbcTemplate, importFileId);
    }

    private long records(long importFileId) {
        return SourceFileFixtures.recordCount(jdbcTemplate, importFileId);
    }

    private long runCount() {
        return count("SELECT COUNT(*) FROM settlement_job_run");
    }

    /** 입금 레코드의 (거래 ID, 소유 파일). */
    private List<String> depositOwners() {
        return jdbcTemplate.query("SELECT bank_transaction_id, import_file_id FROM deposit_record"
                + " ORDER BY bank_transaction_id", (rs, n) -> rs.getString(1) + "@" + rs.getLong(2));
    }

    private void assertSummaryTarget(long importFileId) {
        assertThat(lastRun("summary")).contains("\"importFileId\":" + importFileId);
    }

    @Test
    void rejectedFileThatNowPassesIsLoadedWithSameBytes() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        SourceFileFixtures.rejectWhen(parser, SourceType.TRANSACTIONS, "A", DAY, RejectReason.MERCHANT_MISMATCH);
        assertThatThrownBy(() -> runTransactions(DAY)).isInstanceOf(SourceFileRejectedException.class);
        long id = fileId(DAY);
        byte[] content = SourceFileFixtures.content(jdbcTemplate, id);
        Object hash = fileRow(id).get("content_hash");
        reconcileJob.run(DAY, "ops", "테스트");
        String missingRef = SourceRef.of("FILE", SourceType.TRANSACTIONS.name(), "A", DAY);
        String missingStatus = "SELECT status FROM reconciliation_issue"
                + " WHERE issue_type = 'SOURCE_FILE_MISSING' AND source_ref = ?";
        assertThat(jdbcTemplate.queryForObject(missingStatus, String.class, missingRef)).isEqualTo("WAITING");
        SourceFileFixtures.acceptAgain(parser);

        ImportSourceFileJob.Revalidated result = revalidate(id);

        assertThat(result.before()).isEqualTo(ImportFileStatus.REJECTED);
        assertThat(result.after()).isEqualTo(ImportFileStatus.LOADED);
        assertThat(result.summary().status()).isEqualTo(JobRunStatus.SUCCEEDED);
        assertThat(result.summary().jobType()).isEqualTo(JobType.IMPORT_TRANSACTIONS);
        assertThat(result.summary().scope()).isEqualTo("A");
        assertThat(result.summary().businessDate()).isEqualTo(DAY);
        assertThat(result.summary().counts()).containsEntry("files", 1L).containsEntry("inserted", 1L)
                .containsEntry("importFileId", id);
        assertThat(fileRow(id)).containsEntry("status", "LOADED").containsEntry("reject_reason", null)
                .containsEntry("completeness", "FINAL").containsEntry("row_count", 1)
                .containsEntry("inserted_count", 1).containsEntry("content_hash", hash)
                .containsEntry("reconciled_at", null);
        assertThat(SourceFileFixtures.content(jdbcTemplate, id)).isEqualTo(content);
        assertThat(records(id)).isEqualTo(1);

        reconcileJob.run(DAY, "ops", "테스트");

        assertThat(jdbcTemplate.queryForObject(missingStatus, String.class, missingRef)).isEqualTo("RESOLVED");
    }

    @Test
    void rejectedFileThatStillFailsStaysRejectedWithCurrentReason() {
        byte[] content = deposits("BT-1");
        long id = rejectedDeposits(content);
        SourceFileFixtures.rejectContent(parser, content, RejectReason.MERCHANT_MISMATCH);

        assertThatThrownBy(() -> revalidate(id))
                .isInstanceOfSatisfying(SourceFileRejectedException.class, e -> {
                    assertThat(e.reason()).isEqualTo(RejectReason.MERCHANT_MISMATCH);
                    assertThat(e.importFileId()).isEqualTo(id);
                    assertThat(e.statusBefore()).isEqualTo(ImportFileStatus.REJECTED);
                    assertThat(e.statusAfter()).isEqualTo(ImportFileStatus.REJECTED);
                });

        assertThat(fileRow(id)).containsEntry("status", "REJECTED")
                .containsEntry("reject_reason", "MERCHANT_MISMATCH");
        assertThat(records(id)).isZero();
        assertThat(lastRun("status")).isEqualTo("FAILED");
        assertThat(lastRun("failure_code")).isEqualTo("SOURCE_FILE_REJECTED");
        assertThat(lastRun("failure_detail"))
                .isEqualTo("date=2026-12-16 reason=MERCHANT_MISMATCH file=" + id + " phase=REVALIDATION");
    }

    @Test
    void stuckLoadingFileBecomesRejectedAndItsRowsArePurged() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        runTransactions(DAY);
        long otherSourceFile = fileId(DAY);
        uploadDeposits(deposits("BT-9"));
        long loadedSameSource = lastFileId();
        byte[] stuck = deposits("BT-1", "BT-2");
        long id = stuckDeposits(stuck);
        assertThat(records(id)).isEqualTo(1);
        SourceFileFixtures.rejectContent(parser, stuck, RejectReason.MALFORMED_ROW);
        byte[] next = deposits("BT-3");
        assertThatThrownBy(() -> uploadDeposits(next)).isInstanceOf(SourceFileRejectedException.class);

        assertThatThrownBy(() -> revalidate(id))
                .isInstanceOfSatisfying(SourceFileRejectedException.class, e -> {
                    assertThat(e.statusBefore()).isEqualTo(ImportFileStatus.LOADING);
                    assertThat(e.statusAfter()).isEqualTo(ImportFileStatus.REJECTED);
                });

        assertThat(fileRow(id)).containsEntry("status", "REJECTED").containsEntry("reject_reason", "MALFORMED_ROW")
                .containsEntry("completeness", null).containsEntry("row_count", 0)
                .containsEntry("inserted_count", 0).containsEntry("duplicate_count", 0)
                .containsEntry("conflict_count", 0);
        assertThat(records(id)).isZero();
        assertThat(records(loadedSameSource)).isEqualTo(1);
        assertThat(records(otherSourceFile)).isEqualTo(1);

        uploadDeposits(next);

        assertThat(fileRow(lastFileId())).containsEntry("status", "LOADED");
        assertThat(records(lastFileId())).isEqualTo(1);
    }

    @Test
    void rejectionPurgesRowsOfEveryProviderFileType() {
        acquireOnDay();
        testTime.advance(Duration.ofDays(1));
        // 거래 내역은 지급 그룹을 만들려고 이미 적재했으므로 지우고 중단 파일로 다시 만든다
        jdbcTemplate.update("DELETE FROM provider_transaction_record");
        jdbcTemplate.update("DELETE FROM import_file");
        for (SourceType type : List.of(SourceType.TRANSACTIONS, SourceType.ACQUISITIONS, SourceType.PAYOUTS)) {
            byte[] content = mockGateway.settlementFile(type.fileType(), DAY);
            doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));
            assertThatThrownBy(() -> job.upload(type, "A", DAY, content, "ops", "테스트")).hasMessage("중단");
            reset(hooks);
            long id = lastFileId();
            assertThat(records(id)).as("%s", type).isEqualTo(1);
            SourceFileFixtures.rejectContent(parser, content, RejectReason.MALFORMED_ROW);

            assertThatThrownBy(() -> revalidate(id)).isInstanceOf(SourceFileRejectedException.class);

            assertThat(records(id)).as("%s", type).isZero();
            assertThat(fileRow(id)).containsEntry("status", "REJECTED");
            SourceFileFixtures.acceptAgain(parser);
        }
    }

    @Test
    void interruptedLoadingFileIsFinishedByRevalidation() {
        long id = stuckDeposits(deposits("BT-1", "BT-2", "BT-3"));

        ImportSourceFileJob.Revalidated result = revalidate(id);

        assertThat(result.before()).isEqualTo(ImportFileStatus.LOADING);
        assertThat(result.after()).isEqualTo(ImportFileStatus.LOADED);
        assertThat(result.summary().counts()).containsEntry("files", 1L).containsEntry("inserted", 3L)
                .containsEntry("duplicates", 0L).containsEntry("conflicts", 0L);
        assertThat(fileRow(id)).containsEntry("status", "LOADED").containsEntry("row_count", 3)
                .containsEntry("inserted_count", 3).containsEntry("duplicate_count", 0);
        assertThat(depositOwners()).containsExactly("BT-1@" + id, "BT-2@" + id, "BT-3@" + id);
    }

    @Test
    void loadedOrUnknownFileIsRejectedBeforeAnyRunRow() {
        uploadDeposits(deposits("BT-1"));
        long id = lastFileId();
        Map<String, Object> before = fileRow(id);
        long runs = runCount();

        assertThatThrownBy(() -> revalidate(id)).isInstanceOf(SourceFileAlreadyLoadedException.class);
        assertThatThrownBy(() -> revalidate(id + 999)).isInstanceOf(SourceFileNotFoundException.class);

        assertThat(runCount()).isEqualTo(runs);
        assertThat(fileRow(id)).isEqualTo(before);
    }

    @Test
    void revalidationIsExclusiveWithImportOfSameSourceAndWithReconcile() {
        long id = rejectedDeposits(deposits("BT-1"));
        Map<String, Object> before = fileRow(id);
        AtomicBoolean checked = new AtomicBoolean();
        doAnswer(invocation -> {
            if (checked.compareAndSet(false, true)) {
                long runs = runCount();
                assertThatThrownBy(() -> revalidate(id)).isInstanceOf(SettlementJobRunningException.class);
                assertThat(runCount()).isEqualTo(runs);
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());
        uploadDeposits(deposits("BT-2"));
        assertThat(checked).isTrue();

        runner.run(new JobRequest(JobType.RECONCILE, DAY, "*", "ops", "테스트"), context ->
                assertThatThrownBy(() -> revalidate(id)).isInstanceOf(SettlementJobRunningException.class));

        jdbcTemplate.update("INSERT INTO settlement_run (business_date, revision, status, item_count, prepared_by,"
                + " prepare_reason, prepared_at) VALUES (?, 1, 'PREPARED', 0, 'ops', '테스트', ?)", DAY,
                LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC));
        long runs = runCount();
        assertThatThrownBy(() -> revalidate(id)).isInstanceOf(SettlementCloseInProgressException.class);

        assertThat(runCount()).isEqualTo(runs);
        assertThat(fileRow(id)).isEqualTo(before);
        assertThat(records(id)).isZero();
    }

    @Test
    void rejectedTargetWaitsForStuckLoadingFileOfSameSource() {
        byte[] x = deposits("BT-1", "BT-2");
        long targetId = rejectedDeposits(deposits("BT-1", "BT-3"));
        long stuckId = stuckDeposits(x);
        assertThat(depositOwners()).containsExactly("BT-1@" + stuckId);
        SourceFileFixtures.rejectContent(parser, x, RejectReason.MERCHANT_MISMATCH);
        Map<String, Object> target = fileRow(targetId);
        Map<String, Object> stuck = fileRow(stuckId);

        assertThatThrownBy(() -> revalidate(targetId))
                .isInstanceOfSatisfying(SourceFileRejectedException.class, e -> {
                    assertThat(e.importFileId()).isEqualTo(stuckId);
                    assertThat(e.statusBefore()).isNull();
                    assertThat(e.statusAfter()).isNull();
                });

        assertThat(fileRow(targetId)).isEqualTo(target);
        stuck.put("reject_reason", "MERCHANT_MISMATCH");
        assertThat(fileRow(stuckId)).isEqualTo(stuck);
        assertThat(depositOwners()).containsExactly("BT-1@" + stuckId);
        assertThat(lastRun("failure_detail"))
                .isEqualTo("date=2026-12-16 reason=MERCHANT_MISMATCH file=" + stuckId + " phase=PRECOMPLETION");

        assertThatThrownBy(() -> revalidate(stuckId)).isInstanceOf(SourceFileRejectedException.class);

        assertThat(fileRow(stuckId)).containsEntry("status", "REJECTED");
        assertThat(records(stuckId)).isZero();

        ImportSourceFileJob.Revalidated result = revalidate(targetId);

        assertThat(result.after()).isEqualTo(ImportFileStatus.LOADED);
        assertThat(result.summary().counts()).containsEntry("inserted", 2L).containsEntry("duplicates", 0L);
        assertThat(fileRow(targetId)).containsEntry("status", "LOADED").containsEntry("inserted_count", 2)
                .containsEntry("duplicate_count", 0);
        assertThat(depositOwners()).containsExactly("BT-1@" + targetId, "BT-3@" + targetId);
    }

    @Test
    void resumableLoadingFileIsFinishedBeforeTheRejectedTarget() {
        long targetId = rejectedDeposits(deposits("BT-1", "BT-3"));
        long stuckId = stuckDeposits(deposits("BT-1", "BT-2"));

        ImportSourceFileJob.Revalidated result = revalidate(targetId);

        assertThat(result.after()).isEqualTo(ImportFileStatus.LOADED);
        assertThat(result.summary().counts()).containsEntry("files", 2L).containsEntry("inserted", 3L)
                .containsEntry("duplicates", 1L).containsEntry("importFileId", targetId);
        assertThat(fileRow(stuckId)).containsEntry("status", "LOADED").containsEntry("inserted_count", 2);
        assertThat(fileRow(targetId)).containsEntry("status", "LOADED").containsEntry("inserted_count", 1)
                .containsEntry("duplicate_count", 1);
        assertThat(depositOwners()).containsExactly("BT-1@" + stuckId, "BT-2@" + stuckId, "BT-3@" + targetId);
    }

    @Test
    void secondRevalidationOfSameFileNeverLoadsTwice() {
        long id = rejectedDeposits(deposits("BT-1", "BT-2"));
        long runs = runCount();
        AtomicBoolean checked = new AtomicBoolean();
        doAnswer(invocation -> {
            if (checked.compareAndSet(false, true)) {
                assertThatThrownBy(() -> revalidate(id)).isInstanceOf(SettlementJobRunningException.class);
            }
            return null;
        }).when(hooks).afterChunkCommitted(anyLong(), anyInt());

        revalidate(id);

        assertThat(checked).isTrue();
        assertThatThrownBy(() -> revalidate(id)).isInstanceOf(SourceFileAlreadyLoadedException.class);
        assertThat(runCount()).isEqualTo(runs + 1);
        assertThat(depositOwners()).containsExactly("BT-1@" + id, "BT-2@" + id);
    }

    @Test
    void reopenedFileInterruptedAfterFirstChunkStaysLoadingAndIsResumed() {
        long id = rejectedDeposits(deposits("BT-1", "BT-2"));
        doThrow(new IllegalStateException("중단")).when(hooks).afterChunkCommitted(anyLong(), eq(0));

        assertThatThrownBy(() -> revalidate(id)).hasMessage("중단");

        assertThat(fileRow(id)).containsEntry("status", "LOADING").containsEntry("reject_reason", null)
                .containsEntry("completeness", "FINAL").containsEntry("row_count", 2);
        assertThat(depositOwners()).containsExactly("BT-1@" + id);
        reset(hooks);

        ImportSourceFileJob.Revalidated result = revalidate(id);

        assertThat(result.before()).isEqualTo(ImportFileStatus.LOADING);
        assertThat(fileRow(id)).containsEntry("status", "LOADED").containsEntry("inserted_count", 2);
        assertThat(depositOwners()).containsExactly("BT-1@" + id, "BT-2@" + id);
    }

    @Test
    void runSummaryCarriesTheTargetFileIdEvenWhenTheRunFails() {
        byte[] x = deposits("BT-1", "BT-2");
        long targetId = rejectedDeposits(deposits("BT-3"));
        byte[] targetContent = SourceFileFixtures.content(jdbcTemplate, targetId);
        long stuckId = stuckDeposits(x);

        // 선완료 거부
        SourceFileFixtures.rejectContent(parser, x, RejectReason.MALFORMED_ROW);
        assertThatThrownBy(() -> revalidate(targetId)).isInstanceOf(SourceFileRejectedException.class);
        assertThat(lastRun("status")).isEqualTo("FAILED");
        assertSummaryTarget(targetId);

        // 대상 거부
        assertThatThrownBy(() -> revalidate(stuckId)).isInstanceOf(SourceFileRejectedException.class);
        assertSummaryTarget(stuckId);
        SourceFileFixtures.rejectContent(parser, targetContent, RejectReason.MALFORMED_ROW);
        assertThatThrownBy(() -> revalidate(targetId)).isInstanceOf(SourceFileRejectedException.class);
        assertSummaryTarget(targetId);

        // 성공
        SourceFileFixtures.acceptAgain(parser);
        assertThat(revalidate(targetId).summary().counts()).containsEntry("importFileId", targetId);
        assertThat(lastRun("status")).isEqualTo("SUCCEEDED");
        assertSummaryTarget(targetId);
    }

    @Test
    void revalidationNeverTouchesDownloadedAt() {
        authorize("R-1");
        testTime.advance(Duration.ofDays(1));
        SourceFileFixtures.rejectWhen(parser, SourceType.TRANSACTIONS, "A", DAY, RejectReason.MERCHANT_MISMATCH);
        assertThatThrownBy(() -> runTransactions(DAY)).isInstanceOf(SourceFileRejectedException.class);
        long downloaded = fileId(DAY);
        Object downloadedAt = fileRow(downloaded).get("downloaded_at");
        assertThat(downloadedAt).isNotNull();
        testTime.advance(Duration.ofHours(1));

        assertThatThrownBy(() -> revalidate(downloaded)).isInstanceOf(SourceFileRejectedException.class);
        assertThat(fileRow(downloaded)).containsEntry("downloaded_at", downloadedAt);
        SourceFileFixtures.acceptAgain(parser);
        revalidate(downloaded);
        assertThat(fileRow(downloaded)).containsEntry("status", "LOADED").containsEntry("downloaded_at",
                downloadedAt);

        // 중단된 파일도 통과와 거부 어느 쪽에서나 그대로다
        for (boolean pass : new boolean[] {true, false}) {
            byte[] content = deposits("BT-S" + pass, "BT-T" + pass);
            long stuck = stuckDeposits(content);
            jdbcTemplate.update("UPDATE import_file SET downloaded_at = ? WHERE id = ?",
                    LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC), stuck);
            Object stuckAt = fileRow(stuck).get("downloaded_at");
            testTime.advance(Duration.ofMinutes(1));
            if (pass) {
                revalidate(stuck);
            } else {
                SourceFileFixtures.rejectContent(parser, content, RejectReason.MALFORMED_ROW);
                assertThatThrownBy(() -> revalidate(stuck)).isInstanceOf(SourceFileRejectedException.class);
                SourceFileFixtures.acceptAgain(parser);
            }
            assertThat(fileRow(stuck)).containsEntry("status", pass ? "LOADED" : "REJECTED")
                    .containsEntry("downloaded_at", stuckAt);
        }

        // 업로드로만 들어온 파일은 비어 있는 채다
        long uploaded = rejectedDeposits(deposits("BT-1"));
        revalidate(uploaded);
        assertThat(fileRow(uploaded)).containsEntry("status", "LOADED").containsEntry("downloaded_at", null);
    }
}
