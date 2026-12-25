package com.paymentlab.ops.application;

import com.paymentlab.ops.domain.OpsAuditLog;
import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.settlement.application.DepositRules;
import com.paymentlab.settlement.application.JobMode;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.PayoutGroupDetail;
import com.paymentlab.settlement.application.PayoutGroupKey;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.application.SourceFileRejectedException;
import com.paymentlab.settlement.batch.CloseSettlementJob;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.ImportFile;
import com.paymentlab.settlement.domain.ImportFileStatus;
import com.paymentlab.settlement.domain.IssueClosure;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.PayoutRecord;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SettlementAdjustment;
import com.paymentlab.settlement.domain.SettlementJobRun;
import com.paymentlab.settlement.domain.SourceRef;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.AcquisitionRecordRepository;
import com.paymentlab.settlement.infrastructure.ImportFileRepository;
import com.paymentlab.settlement.infrastructure.IssueClosureRepository;
import com.paymentlab.settlement.infrastructure.PayoutGroupFactsReader;
import com.paymentlab.settlement.infrastructure.PayoutRecordRepository;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.settlement.infrastructure.SettlementAdjustmentRepository;
import com.paymentlab.settlement.infrastructure.SettlementItemRepository;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import com.paymentlab.settlement.infrastructure.SettlementRunRepository;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 정산 작업 실행과 이슈·실행 기록·지급 그룹 조회(설계 5.9). 작업은 기본이 요청 스레드의 동기 실행이고
 * 요청이 고르면 본문만 비동기 실행기에서 돈다. 요청 검증은 실행 기록을 만들기 전에 끝낸다.
 */
@Service
public class OpsSettlementService {

    private static final int MAX_REASON_LENGTH = 200;
    /** settlement_job_run.triggered_by 컬럼 길이. */
    private static final int MAX_TRIGGERED_BY_LENGTH = 64;
    /** payout_record.payout_group_id 컬럼 길이. */
    private static final int MAX_PAYOUT_GROUP_ID_LENGTH = 64;
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    /**
     * 영업일 하한. 내려받기 작업은 전일 파일도 받고, 원천 파일의 시각은 1582-10-15T00:00:00Z보다 이르면
     * 저장할 수 없어 거부한다. 그래서 전일이 1582-10-15가 되는 날부터 받는다.
     */
    private static final LocalDate MIN_DATE = LocalDate.of(1582, 10, 16);

    private final SubmitAcquisitionJob submitAcquisitionJob;
    private final ImportSourceFileJob importSourceFileJob;
    private final ReconcileJob reconcileJob;
    private final CloseSettlementJob closeSettlementJob;
    private final SettlementJobRunRepository runs;
    private final ReconciliationIssueRepository issues;
    private final IssueClosureRepository closures;
    private final SettlementAdjustmentRepository adjustments;
    private final PayoutRecordRepository payouts;
    private final AcquisitionRecordRepository acquisitions;
    private final PayoutGroupFactsReader payoutGroupFacts;
    private final SettlementItemRepository settlementItems;
    private final SettlementRunRepository settlementRuns;
    private final Set<String> settlementProviders;
    private final SettlementProperties properties;
    private final BusinessCalendar calendar;
    private final Clock clock;
    private final JsonMapper jsonMapper;
    private final ImportFileRepository importFiles;
    private final OpsAuditLogRepository auditLogs;

    public OpsSettlementService(SubmitAcquisitionJob submitAcquisitionJob, ImportSourceFileJob importSourceFileJob,
            ReconcileJob reconcileJob, CloseSettlementJob closeSettlementJob, SettlementJobRunRepository runs,
            ReconciliationIssueRepository issues,
            IssueClosureRepository closures, SettlementAdjustmentRepository adjustments,
            PayoutRecordRepository payouts, AcquisitionRecordRepository acquisitions,
            PayoutGroupFactsReader payoutGroupFacts, SettlementItemRepository settlementItems,
            SettlementRunRepository settlementRuns, Set<String> settlementProviders,
            SettlementProperties properties, BusinessCalendar calendar, Clock clock, JsonMapper jsonMapper,
            ImportFileRepository importFiles, OpsAuditLogRepository auditLogs) {
        this.submitAcquisitionJob = submitAcquisitionJob;
        this.importSourceFileJob = importSourceFileJob;
        this.reconcileJob = reconcileJob;
        this.closeSettlementJob = closeSettlementJob;
        this.runs = runs;
        this.issues = issues;
        this.closures = closures;
        this.adjustments = adjustments;
        this.payouts = payouts;
        this.acquisitions = acquisitions;
        this.payoutGroupFacts = payoutGroupFacts;
        this.settlementItems = settlementItems;
        this.settlementRuns = settlementRuns;
        this.settlementProviders = settlementProviders;
        this.properties = properties;
        this.calendar = calendar;
        this.clock = clock;
        this.jsonMapper = jsonMapper;
        this.importFiles = importFiles;
        this.auditLogs = auditLogs;
    }

    public JobRunSummary runJob(String jobType, String businessDate, String provider, String reason,
            String operatorId, boolean async) {
        JobMode mode = async ? JobMode.ASYNC : JobMode.SYNC;
        JobType type = parseName(JobType.class, jobType);
        LocalDate date = parseDate(businessDate);
        requireReason(reason);
        requireNotFuture(date);
        // 입금은 업로드뿐이다
        if (type == JobType.IMPORT_DEPOSITS) {
            throw invalid();
        }
        if (type == JobType.RECONCILE) {
            // 대사는 전체가 대상이라 결제사를 받지 않는다. 영업일이 끝나지 않아도 돌 수 있다
            if (provider != null) {
                throw invalid();
            }
            return reconcileJob.run(date, operatorId, reason, mode);
        }
        requireFinished(date);
        if (type == JobType.CLOSE_SETTLEMENT) {
            // 마감도 전체가 대상이다
            if (provider != null) {
                throw invalid();
            }
            return closeSettlementJob.run(date, operatorId, reason, mode);
        }
        requireProvider(provider);
        return type == JobType.SUBMIT_ACQUISITION
                ? submitAcquisitionJob.run(date, provider, operatorId, reason, mode)
                : importSourceFileJob.run(type, date, provider, operatorId, reason, mode);
    }

    /**
     * 업로드한 파일을 적재한다. 본문은 크기 상한 + 1바이트까지만 읽으며, 상한을 넘으면 적재 작업이 실행 기록을
     * 만들기 전에 거부한다.
     */
    public JobRunSummary upload(String type, String source, String businessDate, String reason, InputStream body,
            String operatorId) {
        SourceType sourceType = parseName(SourceType.class, type);
        LocalDate date = parseDate(businessDate);
        requireReason(reason);
        requireNotFuture(date);
        if (sourceType == SourceType.DEPOSITS) {
            // 은행 입금은 당일에도 확인되므로 영업일이 끝나기를 기다리지 않는다
            requireBankAccount(source);
        } else {
            requireFinished(date);
            requireProvider(source);
        }
        byte[] content = readLimited(body);
        // 빈 본문이 적재까지 가면 REJECTED 파일이 남는다
        if (content.length == 0) {
            throw invalid();
        }
        return importSourceFileJob.upload(sourceType, source, date, content, operatorId, reason);
    }

    /**
     * 중단됐거나 거부된 원천 파일을 다시 판정한다. 대상 파일을 판정했으면 성공이든 거부든 감사 로그를 남긴다. 전후
     * 상태는 실행이 돌려준 값이다. 실행이 끝난 뒤에 파일을 다시 읽으면 다른 실행이 바꾼 값을 적을 수 있다.
     */
    public JobRunSummary revalidate(long importFileId, String reason, String operatorId) {
        requireReason(reason);
        ImportSourceFileJob.Revalidated result;
        try {
            result = importSourceFileJob.revalidate(importFileId, operatorId, reason);
        } catch (SourceFileRejectedException e) {
            // 선완료 거부는 대상을 건드리지 않아 상태가 비어 있다
            if (e.statusBefore() != null) {
                auditRevalidation(operatorId, importFileId, e.statusBefore(), e.statusAfter());
            }
            throw e;
        }
        auditRevalidation(operatorId, importFileId, result.before(), result.after());
        return result.summary();
    }

    private void auditRevalidation(String operatorId, long importFileId, ImportFileStatus before,
            ImportFileStatus after) {
        auditLogs.save(new OpsAuditLog(operatorId, OpsAuditLog.REVALIDATE_SOURCE_FILE, OpsAuditLog.IMPORT_FILE,
                importFileId, before.name(), after.name(), clock.instant().truncatedTo(ChronoUnit.MICROS)));
    }

    @Transactional(readOnly = true)
    public SettlementJobRunPage jobRuns(String jobType, String businessDate, String status, String triggeredBy,
            int page, int size) {
        if (triggeredBy != null) {
            requireTriggeredBy(triggeredBy);
        }
        Page<SettlementJobRun> result = runs.search(
                jobType == null ? null : parseName(JobType.class, jobType),
                businessDate == null ? null : parseDate(businessDate),
                status == null ? null : parseName(JobRunStatus.class, status),
                triggeredBy,
                PageRequest.of(page, size));
        return new SettlementJobRunPage(result.getContent().stream().map(this::toView).toList(), page, size,
                result.getTotalElements());
    }

    /** 조건은 모두 선택이다. 출처는 저장된 값과 그대로 비교한다. */
    @Transactional(readOnly = true)
    public SourceFilePage sourceFiles(String type, String source, String businessDate, String status, int page,
            int size) {
        Page<ImportFile> result = importFiles.search(
                type == null ? null : parseName(SourceType.class, type),
                source,
                businessDate == null ? null : parseDate(businessDate),
                status == null ? null : parseName(ImportFileStatus.class, status),
                PageRequest.of(page, size));
        return new SourceFilePage(result.getContent().stream().map(OpsSettlementService::toView).toList(), page,
                size, result.getTotalElements());
    }

    /** 아무것도 쓰지 않는다. lease가 지난 실행도 그대로 둔다. */
    @Transactional(readOnly = true)
    public SettlementJobRunView jobRun(long id) {
        return runs.findById(id)
                .map(this::toView)
                .orElseThrow(() -> new OpsException(OpsErrorCode.SETTLEMENT_JOB_RUN_NOT_FOUND));
    }

    @Transactional(readOnly = true)
    public SettlementIssuePage issues(SettlementIssueFilter filter, int page, int size) {
        // 처리 구분은 컬럼이 아니므로 그 구분에 속한 유형으로 바꿔 거른다
        List<IssueType> types = Arrays.stream(IssueType.values())
                .filter(type -> filter.handling() == null || type.handling() == filter.handling())
                .toList();
        Page<ReconciliationIssue> result = issues.search(filter.stage(), filter.issueType(), types,
                filter.status(), filter.provider(), filter.from(), filter.to(), PageRequest.of(page, size));
        return new SettlementIssuePage(toViews(result.getContent()), page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public SettlementIssueView issue(long id) {
        return issues.findById(id)
                .map(issue -> toViews(List.of(issue)).getFirst())
                .orElseThrow(() -> new OpsException(OpsErrorCode.ISSUE_NOT_FOUND));
    }

    /** 그 매입 영업일의 지급 예정 그룹과, 그 영업일의 ACQUIRED 결과가 가리키는 그룹을 ID 순으로 준다. */
    @Transactional(readOnly = true)
    public PayoutGroupSummaryView.Listing payoutGroups(String provider, String businessDate) {
        requireProvider(provider);
        LocalDate date = parseDate(businessDate);
        Map<String, PayoutRecord> loaded = payouts.findLoadedByProviderAndBusinessDate(provider, date).stream()
                .collect(Collectors.toMap(PayoutRecord::payoutGroupId, Function.identity()));
        Set<String> groupIds = new TreeSet<>(loaded.keySet());
        groupIds.addAll(acquisitions.findLoadedAcquiredPayoutGroupIds(provider, date));
        return new PayoutGroupSummaryView.Listing(groupIds.stream()
                .map(groupId -> summary(provider, groupId, loaded.get(groupId)))
                .toList());
    }

    /** 대사와 같은 코드로 지금의 값을 계산한다. 아무것도 쓰지 않는다. */
    @Transactional(readOnly = true)
    public PayoutGroupView payoutGroup(String provider, String payoutGroupId) {
        requireProvider(provider);
        requirePayoutGroupId(payoutGroupId);
        PayoutGroupDetail detail = payoutGroupFacts
                .detail(new PayoutGroupKey(provider, payoutGroupId), calendar.today(clock))
                .orElseThrow(() -> new OpsException(OpsErrorCode.PAYOUT_GROUP_NOT_FOUND));
        DepositRules.GroupAmounts amounts = DepositRules.amounts(detail.facts());
        PayoutRecord payout = detail.payout();
        return new PayoutGroupView(provider, payoutGroupId,
                payout == null ? null : new PayoutGroupView.Payout(payout.status(), payout.netAmount(),
                        payout.feeAmount().value(), payout.expectedDate(), payout.merchantId(), payout.currency()),
                detail.acquisitionDates(), detail.facts().finalLoaded(), amounts.ourNet(),
                detail.facts().policyVersion(), detail.facts().feeRate(), amounts.ourFee(), amounts.payoutGross(),
                amounts.expectedDeposit(), amounts.depositSum(),
                issues.findByStageAndSourceRefOrderById(IssueStage.DEPOSIT, payoutSourceRef(provider, payoutGroupId))
                        .stream()
                        .map(issue -> new PayoutGroupView.Issue(issue.issueType().name(), issue.status().name(),
                                issue.expectedAmount(), issue.actualAmount(), issue.difference(),
                                issue.lastSeenAt()))
                        .toList(),
                detail.members(),
                detail.deposits().stream()
                        .map(deposit -> new PayoutGroupView.Deposit(deposit.bankTransactionId(),
                                deposit.actualDate(), deposit.amount().value()))
                        .toList(),
                closeOf(provider, payoutGroupId));
    }

    private PayoutGroupView.Close closeOf(String provider, String payoutGroupId) {
        return settlementItems.findClosedGroupItem(provider, payoutGroupId)
                .map(item -> settlementRuns.findById(item.runId()).orElseThrow())
                .map(run -> new PayoutGroupView.Close(run.id(), run.businessDate(), run.revision()))
                .orElse(null);
    }

    /** onDate는 조회한 영업일의 지급 예정이다. 없으면 다른 영업일로 적재된 지급 예정이 있는지 본다. */
    private PayoutGroupSummaryView summary(String provider, String groupId, PayoutRecord onDate) {
        PayoutRecord payout = onDate != null
                ? onDate
                : payouts.findLoadedByKey(provider, groupId).orElse(null);
        return new PayoutGroupSummaryView(groupId, payout != null,
                payout == null ? null : payout.netAmount(),
                payout == null ? null : payout.expectedDate(),
                issues.countByStageAndSourceRefAndStatusIn(IssueStage.DEPOSIT, payoutSourceRef(provider, groupId),
                        IssueStatus.unresolved()));
    }

    private static String payoutSourceRef(String provider, String payoutGroupId) {
        return SourceRef.of("PAYOUT", provider, payoutGroupId);
    }

    /** YYYY-MM-DD 형식의 날짜만 받는다. */
    public static LocalDate parseDate(String value) {
        if (value == null || !DATE.matcher(value).matches()) {
            throw invalid();
        }
        LocalDate date;
        try {
            date = LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid();
        }
        if (date.isBefore(MIN_DATE)) {
            throw invalid();
        }
        return date;
    }

    private byte[] readLimited(InputStream body) {
        long limit = properties.importFile().maxFileBytes().toBytes();
        try {
            return body.readNBytes((int) Math.min(limit + 1, Integer.MAX_VALUE));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static <E extends Enum<E>> E parseName(Class<E> type, String name) {
        return Arrays.stream(type.getEnumConstants())
                .filter(constant -> constant.name().equals(name))
                .findFirst()
                .orElseThrow(OpsSettlementService::invalid);
    }

    /** 길이는 DB 컬럼처럼 글자(코드 포인트) 수로 잰다. */
    static void requireReason(String reason) {
        if (reason == null || reason.isBlank() || reason.codePointCount(0, reason.length()) > MAX_REASON_LENGTH) {
            throw invalid();
        }
    }

    private void requireNotFuture(LocalDate date) {
        if (date.isAfter(calendar.today(clock))) {
            throw invalid();
        }
    }

    /** 청구, 파일 적재, 마감은 영업일이 끝나야 한다. */
    private void requireFinished(LocalDate date) {
        if (!date.isBefore(calendar.today(clock))) {
            throw invalid();
        }
    }

    /** 설정에 없는 이름이 적재까지 가면 그 출처의 LOADING 파일이 남아 이후 적재가 계속 실패한다. */
    private void requireProvider(String provider) {
        if (provider == null || !settlementProviders.contains(provider)) {
            throw invalid();
        }
    }

    /** 공백만 있는 ID도 적재될 수 있으므로 빈 값인지만 본다. 길이는 코드 포인트 수다. */
    static void requirePayoutGroupId(String payoutGroupId) {
        if (payoutGroupId.isEmpty()
                || payoutGroupId.codePointCount(0, payoutGroupId.length()) > MAX_PAYOUT_GROUP_ID_LENGTH) {
            throw invalid();
        }
    }

    private static void requireTriggeredBy(String triggeredBy) {
        if (triggeredBy.isEmpty()
                || triggeredBy.codePointCount(0, triggeredBy.length()) > MAX_TRIGGERED_BY_LENGTH) {
            throw invalid();
        }
    }

    private void requireBankAccount(String source) {
        if (!properties.bankAccountRef().equals(source)) {
            throw invalid();
        }
    }

    private static OpsException invalid() {
        return new OpsException(OpsErrorCode.INVALID_REQUEST);
    }

    private SettlementJobRunView toView(SettlementJobRun run) {
        Map<String, Long> summary = run.summary() == null
                ? Map.of()
                : jsonMapper.readValue(run.summary(), new TypeReference<Map<String, Long>>() { });
        return new SettlementJobRunView(run.id(), run.jobType().name(), run.businessDate(), run.scope(),
                run.status().name(), run.triggeredBy(), run.reason(), summary, run.startedAt(), run.finishedAt(),
                run.failureCode(), run.failureDetail(),
                run.isExpired(clock.instant().truncatedTo(ChronoUnit.MICROS)));
    }

    /** 종결 기록과 조정 참조는 이슈마다 조회하지 않고 한 번에 읽는다. */
    private List<SettlementIssueView> toViews(List<ReconciliationIssue> found) {
        List<IssueClosure> closed = closures.findByIssueIdInOrderById(
                found.stream().map(ReconciliationIssue::id).toList());
        Map<Long, String> adjustmentRefs = adjustments.findAllById(
                        closed.stream().map(IssueClosure::adjustmentId).filter(Objects::nonNull).distinct().toList())
                .stream()
                .collect(Collectors.toMap(SettlementAdjustment::id, SettlementAdjustment::adjustmentRef));
        Map<Long, List<SettlementIssueView.Closure>> byIssue = closed.stream()
                .collect(Collectors.groupingBy(IssueClosure::issueId, Collectors.mapping(
                        closure -> new SettlementIssueView.Closure(closure.reason(),
                                closure.adjustmentId() == null ? null : adjustmentRefs.get(closure.adjustmentId()),
                                closure.closedBy(), closure.closedAt()),
                        Collectors.toList())));
        return found.stream()
                .map(issue -> toView(issue, byIssue.getOrDefault(issue.id(), List.of())))
                .toList();
    }

    private static SourceFileView toView(ImportFile file) {
        return new SourceFileView(file.id(), file.sourceType().name(), file.source(), file.businessDate(),
                file.status().name(), file.rejectReason(),
                file.completeness() == null ? null : file.completeness().name(), file.rowCount(),
                file.insertedCount(), file.duplicateCount(), file.conflictCount(), file.importedBy(),
                file.createdAt(), file.completedAt(), file.reconciledAt(), file.downloadedAt());
    }

    private static SettlementIssueView toView(ReconciliationIssue issue,
            List<SettlementIssueView.Closure> closures) {
        return new SettlementIssueView(issue.id(), issue.paymentId(), issue.stage().name(), issue.issueType().name(),
                issue.sourceRef(), issue.issueType().handling().name(), issue.status().name(),
                issue.expectedAmount(), issue.actualAmount(), issue.difference(), issue.provider(),
                issue.businessDate(), issue.detail(), issue.firstSeenAt(), issue.lastSeenAt(), issue.resolvedAt(),
                issue.resolutionRef(), closures);
    }
}
