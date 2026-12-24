package com.paymentlab.ops.application;

import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.application.SettlementProperties;
import com.paymentlab.settlement.batch.ImportSourceFileJob;
import com.paymentlab.settlement.batch.ReconcileJob;
import com.paymentlab.settlement.batch.SubmitAcquisitionJob;
import com.paymentlab.settlement.domain.BusinessCalendar;
import com.paymentlab.settlement.domain.IssueType;
import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.ReconciliationIssue;
import com.paymentlab.settlement.domain.SettlementJobRun;
import com.paymentlab.settlement.domain.SourceType;
import com.paymentlab.settlement.infrastructure.ReconciliationIssueRepository;
import com.paymentlab.settlement.infrastructure.SettlementJobRunRepository;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 정산 작업 실행과 이슈·실행 기록 조회(설계 5.9). 작업은 요청 스레드에서 동기로 돌며, 요청 검증은
 * 실행 기록을 만들기 전에 끝낸다.
 */
@Service
public class OpsSettlementService {

    private static final int MAX_REASON_LENGTH = 200;
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    /**
     * 영업일 하한. 내려받기 작업은 전일 파일도 받고, 원천 파일의 시각은 1582-10-15T00:00:00Z보다 이르면
     * 저장할 수 없어 거부한다. 그래서 전일이 1582-10-15가 되는 날부터 받는다.
     */
    private static final LocalDate MIN_DATE = LocalDate.of(1582, 10, 16);

    private final SubmitAcquisitionJob submitAcquisitionJob;
    private final ImportSourceFileJob importSourceFileJob;
    private final ReconcileJob reconcileJob;
    private final SettlementJobRunRepository runs;
    private final ReconciliationIssueRepository issues;
    private final Set<String> settlementProviders;
    private final SettlementProperties properties;
    private final BusinessCalendar calendar;
    private final Clock clock;
    private final JsonMapper jsonMapper;

    public OpsSettlementService(SubmitAcquisitionJob submitAcquisitionJob, ImportSourceFileJob importSourceFileJob,
            ReconcileJob reconcileJob, SettlementJobRunRepository runs, ReconciliationIssueRepository issues,
            Set<String> settlementProviders, SettlementProperties properties, BusinessCalendar calendar,
            Clock clock, JsonMapper jsonMapper) {
        this.submitAcquisitionJob = submitAcquisitionJob;
        this.importSourceFileJob = importSourceFileJob;
        this.reconcileJob = reconcileJob;
        this.runs = runs;
        this.issues = issues;
        this.settlementProviders = settlementProviders;
        this.properties = properties;
        this.calendar = calendar;
        this.clock = clock;
        this.jsonMapper = jsonMapper;
    }

    public JobRunSummary runJob(String jobType, String businessDate, String provider, String reason,
            String operatorId) {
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
            return reconcileJob.run(date, operatorId, reason);
        }
        requireFinished(date);
        requireProvider(provider);
        return type == JobType.SUBMIT_ACQUISITION
                ? submitAcquisitionJob.run(date, provider, operatorId, reason)
                : importSourceFileJob.run(type, date, provider, operatorId, reason);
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

    @Transactional(readOnly = true)
    public SettlementJobRunPage jobRuns(String jobType, String businessDate, String status, int page, int size) {
        Page<SettlementJobRun> result = runs.search(
                jobType == null ? null : parseName(JobType.class, jobType),
                businessDate == null ? null : parseDate(businessDate),
                status == null ? null : parseName(JobRunStatus.class, status),
                PageRequest.of(page, size));
        return new SettlementJobRunPage(result.getContent().stream().map(this::toView).toList(), page, size,
                result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public SettlementIssuePage issues(SettlementIssueFilter filter, int page, int size) {
        // 처리 구분은 컬럼이 아니므로 그 구분에 속한 유형으로 바꿔 거른다
        List<IssueType> types = Arrays.stream(IssueType.values())
                .filter(type -> filter.handling() == null || type.handling() == filter.handling())
                .toList();
        Page<ReconciliationIssue> result = issues.search(filter.stage(), filter.issueType(), types,
                filter.status(), filter.provider(), filter.from(), filter.to(), PageRequest.of(page, size));
        return new SettlementIssuePage(result.getContent().stream().map(OpsSettlementService::toView).toList(),
                page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public SettlementIssueView issue(long id) {
        return issues.findById(id)
                .map(OpsSettlementService::toView)
                .orElseThrow(() -> new OpsException(OpsErrorCode.ISSUE_NOT_FOUND));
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

    private static <E extends Enum<E>> E parseName(Class<E> type, String name) {
        return Arrays.stream(type.getEnumConstants())
                .filter(constant -> constant.name().equals(name))
                .findFirst()
                .orElseThrow(OpsSettlementService::invalid);
    }

    /** 길이는 DB 컬럼처럼 글자(코드 포인트) 수로 잰다. */
    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank() || reason.codePointCount(0, reason.length()) > MAX_REASON_LENGTH) {
            throw invalid();
        }
    }

    private void requireNotFuture(LocalDate date) {
        if (date.isAfter(calendar.today(clock))) {
            throw invalid();
        }
    }

    /** 청구와 파일 적재는 영업일이 끝나야 한다. */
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
                run.status().name(), run.triggeredBy(), run.reason(), summary, run.startedAt(), run.finishedAt());
    }

    private static SettlementIssueView toView(ReconciliationIssue issue) {
        return new SettlementIssueView(issue.id(), issue.paymentId(), issue.stage().name(), issue.issueType().name(),
                issue.sourceRef(), issue.issueType().handling().name(), issue.status().name(),
                issue.expectedAmount(), issue.actualAmount(), issue.difference(), issue.provider(),
                issue.businessDate(), issue.detail(), issue.firstSeenAt(), issue.lastSeenAt(), issue.resolvedAt(),
                issue.resolutionRef());
    }
}
