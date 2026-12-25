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
import com.paymentlab.settlement.application.SettlementHooks;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.application.SettlementJobRunningException;
import com.paymentlab.settlement.application.SettlementSourceUnavailableException;
import com.paymentlab.settlement.application.SourceFileParser;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.support.DepositFile;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerSnapshot;
import com.paymentlab.support.SourceFileFixtures;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 원천 파일 적재 작업(IMPORT_*): 두 영업일 내려받기, 실패 처리, 배타를 검증한다. */
// 거래 몇 건이면 상한을 넘도록 작게 둔다. 1건짜리 파일은 통과한다
@TestPropertySource(properties = "settlement.import.max-file-bytes=600B")
class ImportSourceFileJobTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final LocalDate NEXT_DAY = DAY.plusDays(1);

    @Autowired
    ImportSourceFileJob job;
    @Autowired
    SettlementJobRunner runner;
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
}
