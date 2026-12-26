package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.ParsedSourceFile.AcquisitionRow;
import com.paymentlab.settlement.application.ParsedSourceFile.TransactionRow;
import com.paymentlab.settlement.domain.Completeness;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.SqlBatches;
import com.paymentlab.support.CsvTamper;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.LedgerRows;
import com.paymentlab.support.StatementLog;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 청크 하나 안에서는 적재의 SQL 문장 수가 행 수를 따라 늘지 않는다(5c 설계 6.3 B-8). 기본 청크 500이다. */
@Import(StatementLog.class)
class SourceFileStatementCountTest extends IntegrationTest {

    /** BASE_TIME(2026-12-16T01:00Z)이 속한 영업일. */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @Autowired
    SourceFileImporter importer;
    @Autowired
    SettlementJobRunner runner;
    @Autowired
    StatementLog statements;
    @Autowired
    TransactionChunkLoader transactionLoader;
    @Autowired
    AcquisitionChunkLoader acquisitionLoader;
    @Autowired
    PlatformTransactionManager transactionManager;

    /** 서로 다른 키의 새 행 count개짜리 파일을 적재하며 보낸 문장. */
    private List<String> load(SourceType type, String prefix, int count) {
        List<String> sent = new ArrayList<>();
        byte[] content = file(type, prefix, count);
        runner.run(new JobRequest(JobType.valueOf("IMPORT_" + type.name()), DAY, "A", "ops", "테스트"),
                run -> sent.addAll(statements.capture(
                        () -> assertThat(importer.importFile(type, "A", DAY, content, run).inserted())
                                .isEqualTo(count))));
        return sent;
    }

    private static byte[] file(SourceType type, String prefix, int count) {
        String columns = type == SourceType.TRANSACTIONS
                ? "kind,extTxId,merchantRequestId,originalExtTxId,amount,occurredAt"
                : "externalAcquisitionId,requestId,kind,originalExtTxId,amount,status,rejectCode,acquiredAt,"
                        + "acquisitionDate,payoutGroupId";
        CsvTamper csv = CsvTamper.of(("HEADER," + type + ",A," + DAY + ",FINAL\n" + columns + "\nTRAILER,0,0\n")
                .getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < count; i++) {
            String key = prefix + i;
            csv.addRow(type == SourceType.TRANSACTIONS
                    ? Arrays.asList("AUTH", key, "REQ-" + key, "", "100", DAY + "T01:00:00Z")
                    : Arrays.asList(key, "ACQ-" + key, "PURCHASE", "ORIGINAL-" + key, "100", "ACQUIRED", "",
                            DAY + "T02:00:00Z", DAY.toString(), "GROUP-1"));
        }
        return csv.build();
    }

    /** 청크 크기를 500보다 크게 설정해도 한 문장의 키와 행은 500을 넘지 않는다. */
    @Test
    void statementsStayWithinBatchSize() {
        int count = SqlBatches.SIZE + 1;
        LedgerRows rows = new LedgerRows(jdbcTemplate, transactionManager, testTime, DAY);
        long transactionFile = rows.file("TRANSACTIONS", "A", "LOADING");
        long acquisitionFile = rows.file("ACQUISITIONS", "A", "LOADING");
        Instant time = Instant.parse(DAY + "T01:00:00Z");
        List<TransactionRow> transactions = IntStream.range(0, count)
                .mapToObj(i -> new TransactionRow(i + 3, "AUTH", "T" + i, "REQ-" + i, null, 100, time))
                .toList();
        List<AcquisitionRow> acquisitions = IntStream.range(0, count)
                .mapToObj(i -> new AcquisitionRow(i + 3, "AQ-" + i, "ACQ-" + i, "PURCHASE", "O-" + i, 100,
                        "ACQUIRED", null, time, DAY, "G-1"))
                .toList();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        List<String> sent = new ArrayList<>();

        runner.run(new JobRequest(JobType.IMPORT_ACQUISITIONS, DAY, "A", "ops", "테스트"),
                run -> sent.addAll(statements.capture(() -> transaction.executeWithoutResult(status -> {
                    assertThat(transactionLoader.load(parsed(SourceType.TRANSACTIONS, transactions, List.of()),
                            transactions, transactionFile, run)).isEqualTo(new ChunkTally(count, 0, 0));
                    assertThat(acquisitionLoader.load(parsed(SourceType.ACQUISITIONS, List.of(), acquisitions),
                            acquisitions, acquisitionFile, run)).isEqualTo(new ChunkTally(count, 0, 0));
                }))));

        assertThat(StatementLog.longestInList(sent)).isEqualTo(SqlBatches.SIZE);
        // 자리표시자가 가장 많은 여러 행 INSERT가 500행이다
        assertThat(sent.stream().filter(sql -> sql.startsWith("INSERT INTO acquisition_record"))
                .map(sql -> sql.chars().filter(c -> c == '?').count()))
                .containsExactly(SqlBatches.SIZE * 14L, 14L);
    }

    private static ParsedSourceFile parsed(SourceType type, List<TransactionRow> transactions,
            List<AcquisitionRow> acquisitions) {
        return new ParsedSourceFile(type, "A", DAY, Completeness.FINAL, transactions, acquisitions, List.of(),
                List.of());
    }

    @Test
    void statementCountDoesNotGrow() {
        for (SourceType type : List.of(SourceType.TRANSACTIONS, SourceType.ACQUISITIONS)) {
            List<String> few = load(type, type.name() + "-F", 3);
            List<String> many = load(type, type.name() + "-M", 30);

            assertThat(few).isNotEmpty();
            assertThat(many).as(type.name()).hasSameSizeAs(few);
        }
    }
}
