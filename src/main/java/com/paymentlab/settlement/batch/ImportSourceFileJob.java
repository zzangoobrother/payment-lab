package com.paymentlab.settlement.batch;

import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.settlement.application.FailureNote;
import com.paymentlab.settlement.application.JobRequest;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.RejectReason;
import com.paymentlab.settlement.application.RunContext;
import com.paymentlab.settlement.application.RunGuard;
import com.paymentlab.settlement.application.SettlementJobRunner;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.application.SettlementSourceUnavailableException;
import com.paymentlab.settlement.application.SourceFileImporter;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.SourceType;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 원천 파일 적재 작업(IMPORT_*). 내려받기와 업로드는 같은 검증·적재를 탄다. 입금은 업로드로만 들어온다.
 */
@Component
public class ImportSourceFileJob {

    private final SettlementJobRunner runner;
    private final SourceFileImporter importer;
    private final SettlementGateway gateway;
    private final SettlementProperties properties;
    private final RunGuard guard;
    private final TransactionTemplate tx;

    public ImportSourceFileJob(SettlementJobRunner runner, SourceFileImporter importer, SettlementGateway gateway,
            SettlementProperties properties, RunGuard guard, PlatformTransactionManager transactionManager) {
        this.runner = runner;
        this.importer = importer;
        this.gateway = gateway;
        this.properties = properties;
        this.guard = guard;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /**
     * 전 영업일과 businessDate의 파일을 차례로 내려받아 적재한다. 한 파일을 받지 못하거나 거부해도 다른 파일은
     * 적재하며, 그 뒤 처음 만난 실패를 던진다.
     */
    public JobRunSummary run(JobType type, LocalDate businessDate, String provider, String triggeredBy,
            String reason) {
        SourceType sourceType = sourceTypeOf(type);
        JobRequest request = new JobRequest(type, businessDate, provider, triggeredBy, reason);
        return runner.run(request, run -> {
            initCounts(run);
            RuntimeException failure = null;
            for (LocalDate date : List.of(businessDate.minusDays(1), businessDate)) {
                try {
                    downloadAndImport(sourceType, provider, date, run);
                } catch (SettlementSourceUnavailableException e) {
                    note(run, date, e.reason());
                    failure = failure == null ? e : failure;
                } catch (SourceFileRejectedException e) {
                    note(run, date, e.reason().name());
                    failure = failure == null ? e : failure;
                }
            }
            if (failure != null) {
                throw failure;
            }
        });
    }

    /** 업로드한 파일 하나를 적재한다. 크기 상한을 넘으면 실행 기록을 만들지 않는다. */
    public JobRunSummary upload(SourceType type, String source, LocalDate businessDate, byte[] content,
            String triggeredBy, String reason) {
        if (content.length > maxFileBytes()) {
            throw new SourceFileRejectedException(RejectReason.TOO_LARGE);
        }
        JobRequest request = new JobRequest(jobTypeOf(type), businessDate, source, triggeredBy, reason);
        return runner.run(request, run -> {
            initCounts(run);
            try {
                importer.importFile(type, source, businessDate, content, run);
            } catch (SourceFileRejectedException e) {
                note(run, businessDate, e.reason().name());
                throw e;
            }
        });
    }

    private void downloadAndImport(SourceType type, String provider, LocalDate date, RunContext run) {
        // 지급 예정 내려받기는 결제사의 영업일을 닫아 되돌릴 수 없다. 요청 직전에 소유를 확인하고 lease를 연장한다.
        // 트랜잭션은 여기서 끝낸다. 외부 호출 중에는 트랜잭션도 행 잠금도 잡지 않는다
        tx.executeWithoutResult(status -> guard.requireOwned(run));
        SettlementFileResult result = gateway.download(provider, type.fileType(), date, maxFileBytes());
        switch (result) {
            case SettlementFileResult.Downloaded downloaded ->
                    importer.importFile(type, provider, date, downloaded.content(), run);
            case SettlementFileResult.TooLarge tooLarge ->
                    throw new SourceFileRejectedException(RejectReason.TOO_LARGE);
            case SettlementFileResult.Unavailable unavailable ->
                    throw new SettlementSourceUnavailableException(provider, type, date, unavailable.reason());
        }
    }

    private static void note(RunContext run, LocalDate date, String reason) {
        run.failures().add(new FailureNote(date, reason, null, FailureNote.Phase.LOAD));
    }

    private long maxFileBytes() {
        return properties.importFile().maxFileBytes().toBytes();
    }

    /** 해당 건이 없어도 요약에 0으로 남긴다. */
    private static void initCounts(RunContext run) {
        for (String key : List.of("files", "inserted", "duplicates", "conflicts")) {
            run.counters().add(key, 0);
        }
    }

    private static SourceType sourceTypeOf(JobType type) {
        return switch (type) {
            case IMPORT_TRANSACTIONS -> SourceType.TRANSACTIONS;
            case IMPORT_ACQUISITIONS -> SourceType.ACQUISITIONS;
            case IMPORT_PAYOUTS -> SourceType.PAYOUTS;
            default -> throw new IllegalArgumentException("내려받아 적재하는 작업 종류가 아닙니다: " + type);
        };
    }

    private static JobType jobTypeOf(SourceType type) {
        return switch (type) {
            case TRANSACTIONS -> JobType.IMPORT_TRANSACTIONS;
            case ACQUISITIONS -> JobType.IMPORT_ACQUISITIONS;
            case PAYOUTS -> JobType.IMPORT_PAYOUTS;
            case DEPOSITS -> JobType.IMPORT_DEPOSITS;
        };
    }
}
