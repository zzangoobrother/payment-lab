package com.paymentlab.settlement.application;

import com.paymentlab.settlement.application.ParsedSourceFile.AcquisitionRow;
import com.paymentlab.settlement.application.ParsedSourceFile.DepositRow;
import com.paymentlab.settlement.application.ParsedSourceFile.PayoutRow;
import com.paymentlab.settlement.application.ParsedSourceFile.TransactionRow;
import com.paymentlab.settlement.domain.AcquisitionKind;
import com.paymentlab.settlement.domain.AcquisitionRecord;
import com.paymentlab.settlement.domain.Completeness;
import com.paymentlab.settlement.domain.DepositRecord;
import com.paymentlab.settlement.domain.ImportFile;
import com.paymentlab.settlement.domain.ImportFileStatus;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.PayoutRecord;
import com.paymentlab.settlement.domain.ProviderTransactionRecord;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordRepository;
import com.paymentlab.settlement.infrastructure.AcquisitionRequestRepository;
import com.paymentlab.settlement.infrastructure.DepositRecordRepository;
import com.paymentlab.settlement.infrastructure.ImportFileRepository;
import com.paymentlab.settlement.infrastructure.PayoutRecordRepository;
import com.paymentlab.settlement.infrastructure.ProviderTransactionRecordRepository;
import com.paymentlab.shared.money.Money;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 원천 파일을 원본과 함께 보존하고 행을 원천 레코드로 적재한다(설계 5.5). 청크마다 트랜잭션 하나이며,
 * 중간에 끊긴 파일은 LOADING으로 남아 그 레코드가 대사에 보이지 않다가 다음 적재가 먼저 끝낸다.
 */
@Service
public class SourceFileImporter {

    private enum Outcome {
        INSERTED,
        DUPLICATE,
        CONFLICT
    }

    private final ImportFileRepository files;
    private final ProviderTransactionRecordRepository transactions;
    private final AcquisitionRecordRepository acquisitions;
    private final AcquisitionRequestRepository requests;
    private final PayoutRecordRepository payouts;
    private final DepositRecordRepository deposits;
    private final SourceFileParser parser;
    private final IssueRecorder issueRecorder;
    private final RunGuard guard;
    private final SettlementHooks hooks;
    private final SettlementProperties properties;
    private final Clock clock;
    private final TransactionTemplate writeTx;

    public SourceFileImporter(ImportFileRepository files, ProviderTransactionRecordRepository transactions,
            AcquisitionRecordRepository acquisitions, AcquisitionRequestRepository requests,
            PayoutRecordRepository payouts, DepositRecordRepository deposits, SourceFileParser parser,
            IssueRecorder issueRecorder, RunGuard guard, SettlementHooks hooks, SettlementProperties properties,
            Clock clock, PlatformTransactionManager transactionManager) {
        this.files = files;
        this.transactions = transactions;
        this.acquisitions = acquisitions;
        this.requests = requests;
        this.payouts = payouts;
        this.deposits = deposits;
        this.parser = parser;
        this.issueRecorder = issueRecorder;
        this.guard = guard;
        this.hooks = hooks;
        this.properties = properties;
        this.clock = clock;
        this.writeTx = new TransactionTemplate(transactionManager);
    }

    /**
     * 같은 (type, source)의 중단된 파일을 먼저 끝낸 뒤 이 파일을 적재한다. 처리 건수는 run.counters()에도 쌓는다.
     *
     * @throws SourceFileRejectedException 검증을 통과하지 못했거나 이미 거부한 파일일 때
     */
    @Transactional(propagation = Propagation.NEVER)
    public ImportSummary importFile(SourceType type, String source, LocalDate businessDate, byte[] content,
            RunContext run) {
        return importContent(type, source, businessDate, content, false, run);
    }

    /**
     * 결제사에서 내려받은 파일을 importFile과 같게 적재하고, 이 바이트의 파일 행(상태를 가리지 않는다)에 내려받은
     * 시각을 적는다.
     *
     * @throws SourceFileRejectedException 검증을 통과하지 못했거나 이미 거부한 파일일 때
     */
    @Transactional(propagation = Propagation.NEVER)
    public ImportSummary importDownloaded(SourceType type, String source, LocalDate businessDate, byte[] content,
            RunContext run) {
        return importContent(type, source, businessDate, content, true, run);
    }

    /**
     * 중단(LOADING)됐거나 거부(REJECTED)된 파일을 저장해 둔 원본으로 지금의 규칙에 맞춰 다시 판정한다. 내려받은 시각은
     * 바꾸지 않는다. 대상이 LOADED가 아님은 호출자가 배타를 얻은 뒤에 확인한다.
     *
     * @throws SourceFileRejectedException 대상이 거부됐거나, 대상보다 먼저 끝낼 중단 파일이 거부됐을 때
     */
    @Transactional(propagation = Propagation.NEVER)
    public ImportSummary revalidate(long importFileId, RunContext run) {
        ImportFile target = files.findById(importFileId).orElseThrow();
        ImportFileStatus before = target.status();
        // 거부했던 파일도 새 파일처럼 같은 출처의 중단 파일을 먼저 끝낸 뒤에 적재한다
        if (before == ImportFileStatus.REJECTED) {
            for (long loadingId : files.findLoadingIds(target.sourceType(), target.source())) {
                resume(loadingId, run);
            }
        }

        ParsedSourceFile parsed;
        try {
            parsed = parser.parse(target.sourceType(), target.source(), target.businessDate(),
                    files.findContentById(importFileId));
        } catch (SourceFileRejectedException e) {
            rejectTarget(importFileId, e.reason(), run);
            throw SourceFileRejectedException.onRevalidation(e.reason(), importFileId, target.businessDate(), before,
                    ImportFileStatus.REJECTED);
        }
        if (before == ImportFileStatus.REJECTED) {
            // load가 청크마다 커밋하므로 이 트랜잭션은 여기서 끝낸다
            writeTx.executeWithoutResult(tx -> {
                guard.requireOwned(run);
                files.findById(importFileId).orElseThrow()
                        .reopenForLoad(parsed.completeness(), rows(parsed).size());
            });
        }
        return load(importFileId, parsed, run);
    }

    /** 중단된 파일이면 넣어 둔 레코드를 지우고 REJECTED로 바꾼다. 거부했던 파일이면 사유만 고친다. */
    private void rejectTarget(long importFileId, RejectReason reason, RunContext run) {
        writeTx.executeWithoutResult(tx -> {
            guard.requireOwned(run);
            ImportFile file = files.findById(importFileId).orElseThrow();
            if (file.status() == ImportFileStatus.LOADING) {
                transactions.deleteByImportFileId(importFileId);
                acquisitions.deleteByImportFileId(importFileId);
                payouts.deleteByImportFileId(importFileId);
                deposits.deleteByImportFileId(importFileId);
                file.reject(reason.name());
            } else if (!reason.name().equals(file.rejectReason())) {
                file.changeRejectReason(reason.name());
            }
        });
    }

    private ImportSummary importContent(SourceType type, String source, LocalDate businessDate, byte[] content,
            boolean downloaded, RunContext run) {
        String hash = sha256(content);
        // 선완료가 거부돼도 내려받은 사실은 남아야 하므로(지급 예정이면 결제사의 영업일이 이미 닫혔다) 먼저 적는다
        if (downloaded) {
            files.findBySourceTypeAndSourceAndBusinessDateAndContentHash(type, source, businessDate, hash)
                    .ifPresent(file -> markDownloaded(file.id(), run));
        }
        for (long loadingId : files.findLoadingIds(type, source)) {
            resume(loadingId, run);
        }

        Optional<ImportFile> existing =
                files.findBySourceTypeAndSourceAndBusinessDateAndContentHash(type, source, businessDate, hash);
        if (existing.isPresent()) {
            return known(existing.get(), run);
        }

        ParsedSourceFile parsed;
        try {
            parsed = parser.parse(type, source, businessDate, content);
        } catch (SourceFileRejectedException e) {
            long rejectedId = create(type, source, businessDate, hash, content, 0, ImportFileStatus.REJECTED, null,
                    e.reason(), downloaded, run);
            throw new SourceFileRejectedException(e.reason(), rejectedId, businessDate, FailureNote.Phase.LOAD);
        }
        long importFileId = create(type, source, businessDate, hash, content, rows(parsed).size(),
                ImportFileStatus.LOADING, parsed.completeness(), null, downloaded, run);
        return load(importFileId, parsed, run);
    }

    private ImportSummary known(ImportFile file, RunContext run) {
        if (file.status() == ImportFileStatus.REJECTED) {
            throw new SourceFileRejectedException(RejectReason.valueOf(file.rejectReason()), file.id(),
                    file.businessDate(), FailureNote.Phase.LOAD);
        }
        // 이 실행에서 방금 끝낸 파일이면 이미 반영했다
        if (run.counters().markFile(file.id())) {
            writeTx.executeWithoutResult(status -> {
                guard.requireOwned(run);
                count(run, file.insertedCount(), file.duplicateCount(), file.conflictCount());
                run.counters().add("files", 1);
                guard.saveProgress(run);
            });
        }
        return summary(file, true);
    }

    private long create(SourceType type, String source, LocalDate businessDate, String hash, byte[] content,
            int rowCount, ImportFileStatus status, Completeness completeness, RejectReason reason,
            boolean downloaded, RunContext run) {
        return writeTx.execute(tx -> {
            guard.requireOwned(run);
            files.insert(type.name(), source, businessDate, hash, content, rowCount, status.name(),
                    reason == null ? null : reason.name(), completeness == null ? null : completeness.name(),
                    run.request().triggeredBy(),
                    clock.instant().truncatedTo(ChronoUnit.MICROS));
            ImportFile file = files
                    .findBySourceTypeAndSourceAndBusinessDateAndContentHash(type, source, businessDate, hash)
                    .orElseThrow();
            if (downloaded) {
                file.markDownloaded(clock.instant());
            }
            return file.id();
        });
    }

    private void markDownloaded(long importFileId, RunContext run) {
        writeTx.executeWithoutResult(tx -> {
            guard.requireOwned(run);
            files.findById(importFileId).orElseThrow().markDownloaded(clock.instant());
        });
    }

    /** 저장해 둔 원본으로 중단된 파일을 처음부터 다시 훑는다. */
    private void resume(long importFileId, RunContext run) {
        ImportFile file = files.findById(importFileId).orElseThrow();
        ParsedSourceFile parsed;
        try {
            parsed = parser.parse(file.sourceType(), file.source(), file.businessDate(),
                    files.findContentById(importFileId));
        } catch (SourceFileRejectedException e) {
            // 상태와 넣어 둔 레코드는 그대로 두고 사유만 남긴다
            writeTx.executeWithoutResult(tx -> {
                guard.requireOwned(run);
                files.findById(importFileId).orElseThrow().noteStuck(e.reason().name());
            });
            throw new SourceFileRejectedException(e.reason(), importFileId, file.businessDate(),
                    FailureNote.Phase.PRECOMPLETION);
        }
        load(importFileId, parsed, run);
    }

    private ImportSummary load(long importFileId, ParsedSourceFile parsed, RunContext run) {
        List<?> rows = rows(parsed);
        int chunkSize = properties.importFile().chunkSize();
        int chunkIndex = 0;
        for (int from = 0; from < rows.size(); from += chunkSize, chunkIndex++) {
            List<?> chunk = rows.subList(from, Math.min(from + chunkSize, rows.size()));
            loadChunk(importFileId, parsed, chunk, chunkIndex == 0, run);
            hooks.afterChunkCommitted(importFileId, chunkIndex);
        }
        return writeTx.execute(tx -> {
            guard.requireOwned(run);
            ImportFile file = files.findById(importFileId).orElseThrow();
            file.markLoaded(clock.instant());
            run.counters().markFile(importFileId);
            run.counters().add("files", 1);
            guard.saveProgress(run);
            return summary(file, false);
        });
    }

    private void loadChunk(long importFileId, ParsedSourceFile parsed, List<?> chunk, boolean first,
            RunContext run) {
        writeTx.executeWithoutResult(tx -> {
            guard.requireOwned(run);
            ImportFile file = files.findById(importFileId).orElseThrow();
            if (first) {
                file.resetCounts();
            }
            int[] tally = new int[Outcome.values().length];
            for (Object row : chunk) {
                Outcome outcome = switch (row) {
                    case TransactionRow transaction -> store(transaction, parsed, importFileId, run);
                    case AcquisitionRow acquisition -> store(acquisition, parsed, importFileId, run);
                    case PayoutRow payout -> store(payout, parsed, importFileId, run);
                    case DepositRow deposit -> store(deposit, parsed, importFileId, run);
                    default -> throw new IllegalStateException("알 수 없는 행입니다: " + row.getClass());
                };
                tally[outcome.ordinal()]++;
            }
            int inserted = tally[Outcome.INSERTED.ordinal()];
            int duplicates = tally[Outcome.DUPLICATE.ordinal()];
            int conflicts = tally[Outcome.CONFLICT.ordinal()];
            file.addCounts(inserted, duplicates, conflicts);
            count(run, inserted, duplicates, conflicts);
            guard.saveProgress(run);
        });
    }

    private Outcome store(TransactionRow row, ParsedSourceFile parsed, long importFileId, RunContext run) {
        String provider = parsed.source();
        LocalDate date = parsed.businessDate();
        Money amount = Money.won(row.amount());
        Optional<ProviderTransactionRecord> found =
                transactions.findByProviderAndKindAndExtTxId(provider, row.kind(), row.extTxId());
        if (found.isEmpty()) {
            transactions.save(new ProviderTransactionRecord(provider, row.kind(), row.extTxId(),
                    row.merchantRequestId(), row.originalExtTxId(), amount, row.occurredAt(), date, importFileId,
                    row.lineNo()));
            return Outcome.INSERTED;
        }
        ProviderTransactionRecord existing = found.get();
        // 이 파일이 끊기기 전에 넣은 행이다
        if (existing.isFrom(importFileId, row.lineNo())) {
            return Outcome.INSERTED;
        }
        List<String> differing = existing.differingFields(row.merchantRequestId(), row.originalExtTxId(),
                row.occurredAt(), date);
        if (differing.isEmpty() && existing.amount().equals(amount)) {
            return Outcome.DUPLICATE;
        }
        conflict(IssueStage.AUTHORIZATION, SourceRef.of("SRC", SourceType.TRANSACTIONS.name(), provider, row.kind(),
                row.extTxId(), importFileId, row.lineNo()), existing.amount().value(), amount.value(), differing,
                provider, parsed, run);
        return Outcome.CONFLICT;
    }

    private Outcome store(AcquisitionRow row, ParsedSourceFile parsed, long importFileId, RunContext run) {
        String provider = parsed.source();
        Money amount = Money.won(row.amount());
        AcquisitionKind kind = AcquisitionKind.valueOf(row.kind());
        Optional<AcquisitionRecord> found =
                acquisitions.findByProviderAndExternalAcquisitionId(provider, row.externalAcquisitionId());
        if (found.isEmpty()) {
            // 청구 전송(TX-A)도 같은 행을 잠그므로 결과 적재와 전송의 선후가 정해진다(설계 5.4)
            boolean preceded = requests.findByProviderAndRequestIdForUpdate(provider, row.requestId())
                    .map(request -> request.submitCount() == 0)
                    .orElse(true);
            acquisitions.save(new AcquisitionRecord(provider, row.externalAcquisitionId(), row.requestId(), kind,
                    amount, row.status(), row.rejectCode(), row.acquiredAt(), row.acquisitionDate(), preceded,
                    row.originalExtTxId(), row.payoutGroupId(), importFileId, row.lineNo()));
            return Outcome.INSERTED;
        }
        AcquisitionRecord existing = found.get();
        if (existing.isFrom(importFileId, row.lineNo())) {
            return Outcome.INSERTED;
        }
        List<String> differing = existing.differingFields(row.requestId(), kind, row.status(), row.rejectCode(),
                row.acquiredAt(), row.acquisitionDate(), row.originalExtTxId(), row.payoutGroupId());
        if (differing.isEmpty() && existing.amount().equals(amount)) {
            return Outcome.DUPLICATE;
        }
        conflict(IssueStage.ACQUISITION, SourceRef.of("SRC", SourceType.ACQUISITIONS.name(), provider,
                row.externalAcquisitionId(), importFileId, row.lineNo()), existing.amount().value(), amount.value(),
                differing, provider, parsed, run);
        return Outcome.CONFLICT;
    }

    private Outcome store(PayoutRow row, ParsedSourceFile parsed, long importFileId, RunContext run) {
        String provider = parsed.source();
        LocalDate date = parsed.businessDate();
        Money fee = Money.won(row.feeAmount());
        Optional<PayoutRecord> found = payouts.findByProviderAndPayoutGroupId(provider, row.payoutGroupId());
        if (found.isEmpty()) {
            payouts.save(new PayoutRecord(provider, row.payoutGroupId(), row.merchantId(), date, row.expectedDate(),
                    row.netAmount(), fee, row.currency(), row.status(), importFileId, row.lineNo()));
            return Outcome.INSERTED;
        }
        PayoutRecord existing = found.get();
        if (existing.isFrom(importFileId, row.lineNo())) {
            return Outcome.INSERTED;
        }
        List<String> differing = existing.differingFields(row.merchantId(), date, row.expectedDate(), fee,
                row.currency(), row.status());
        if (differing.isEmpty() && existing.netAmount() == row.netAmount()) {
            return Outcome.DUPLICATE;
        }
        conflict(IssueStage.DEPOSIT, SourceRef.of("SRC", SourceType.PAYOUTS.name(), provider, row.payoutGroupId(),
                importFileId, row.lineNo()), existing.netAmount(), row.netAmount(), differing, provider, parsed, run);
        return Outcome.CONFLICT;
    }

    private Outcome store(DepositRow row, ParsedSourceFile parsed, long importFileId, RunContext run) {
        String bankAccountRef = parsed.source();
        Money amount = Money.won(row.amount());
        Optional<DepositRecord> found =
                deposits.findByBankAccountRefAndBankTransactionId(bankAccountRef, row.bankTransactionId());
        if (found.isEmpty()) {
            deposits.save(new DepositRecord(bankAccountRef, row.bankTransactionId(), row.payoutRef(),
                    row.actualDate(), amount, importFileId, row.lineNo()));
            return Outcome.INSERTED;
        }
        DepositRecord existing = found.get();
        if (existing.isFrom(importFileId, row.lineNo())) {
            return Outcome.INSERTED;
        }
        List<String> differing = existing.differingFields(row.payoutRef(), row.actualDate());
        if (differing.isEmpty() && existing.amount().equals(amount)) {
            return Outcome.DUPLICATE;
        }
        // 입금 파일의 출처는 계좌 참조이지 결제사가 아니므로 provider를 비운다
        conflict(IssueStage.DEPOSIT, SourceRef.of("SRC", SourceType.DEPOSITS.name(), bankAccountRef,
                row.bankTransactionId(), importFileId, row.lineNo()), existing.amount().value(), amount.value(),
                differing, null, parsed, run);
        return Outcome.CONFLICT;
    }

    /** detail에는 달랐던 필드 이름만 남긴다. 값은 넣지 않는다. */
    private void conflict(IssueStage stage, String sourceRef, long expected, long actual, List<String> differing,
            String provider, ParsedSourceFile parsed, RunContext run) {
        issueRecorder.recordConflict(stage, sourceRef, expected, actual,
                differing.isEmpty() ? null : String.join(", ", differing), provider, parsed.businessDate(), run);
    }

    private static void count(RunContext run, int inserted, int duplicates, int conflicts) {
        run.counters().add("inserted", inserted);
        run.counters().add("duplicates", duplicates);
        run.counters().add("conflicts", conflicts);
    }

    private static List<?> rows(ParsedSourceFile parsed) {
        return switch (parsed.type()) {
            case TRANSACTIONS -> parsed.transactions();
            case ACQUISITIONS -> parsed.acquisitions();
            case PAYOUTS -> parsed.payouts();
            case DEPOSITS -> parsed.deposits();
        };
    }

    private static ImportSummary summary(ImportFile file, boolean alreadyKnown) {
        return new ImportSummary(file.id(), file.status(), file.insertedCount(), file.duplicateCount(),
                file.conflictCount(), alreadyKnown);
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 지원하지 않는 런타임입니다", e);
        }
    }
}
