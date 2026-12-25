package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import com.paymentlab.ops.application.OpsException;
import com.paymentlab.ops.application.OpsSettlementService;
import com.paymentlab.ops.application.PayoutGroupSummaryView;
import com.paymentlab.ops.application.PayoutGroupView;
import com.paymentlab.ops.application.SettlementIssueFilter;
import com.paymentlab.ops.application.SettlementIssuePage;
import com.paymentlab.ops.application.SettlementIssueView;
import com.paymentlab.ops.application.SettlementJobRunPage;
import com.paymentlab.ops.application.SettlementJobRunView;
import com.paymentlab.ops.application.SourceFilePage;
import com.paymentlab.settlement.application.JobRunSummary;
import com.paymentlab.settlement.domain.IssueHandling;
import com.paymentlab.settlement.domain.IssueStage;
import com.paymentlab.settlement.domain.IssueStatus;
import com.paymentlab.settlement.domain.IssueType;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.util.Collections;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 정산 작업 실행과 이슈·실행 기록 조회 운영 API. 인증은 OpsAuthInterceptor가 먼저 처리한다. */
@RestController
@RequestMapping("/v1/ops/settlement")
public class OpsSettlementController {

    private static final int MAX_PAGE_SIZE = 100;

    private final OpsSettlementService service;

    public OpsSettlementController(OpsSettlementService service) {
        this.service = service;
    }

    /** async면 시작만 하고 202를 답한다. 결과는 Location의 실행 기록으로 본다. */
    @PostMapping("/jobs")
    public ResponseEntity<JobRunSummary> runJob(@RequestBody SettlementJobRequest body,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        boolean async = Boolean.TRUE.equals(body.async());
        JobRunSummary summary = service.runJob(body.jobType(), body.businessDate(), body.provider(), body.reason(),
                operatorId, async);
        return async
                ? ResponseEntity.accepted()
                        .location(URI.create("/v1/ops/settlement/job-runs/" + summary.runId()))
                        .body(summary)
                : ResponseEntity.ok(summary);
    }

    /** 본문은 CSV 바이트 그대로다. 크기 상한까지만 읽으려고 요청 스트림을 직접 넘긴다. */
    @PostMapping(path = "/source-files", consumes = "text/csv")
    public JobRunSummary upload(@RequestParam("type") String type, @RequestParam("source") String source,
            @RequestParam("businessDate") String businessDate, @RequestParam("reason") String reason,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId,
            HttpServletRequest request) throws IOException {
        return service.upload(type, source, businessDate, reason, request.getInputStream(), operatorId);
    }

    @PostMapping("/source-files/{id}/revalidate")
    public JobRunSummary revalidate(@PathVariable("id") long id, @RequestBody SourceFileRevalidateRequest body,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        return service.revalidate(id, body.reason(), operatorId);
    }

    @GetMapping("/source-files")
    public SourceFilePage sourceFiles(
            @RequestParam(name = "type", required = false) String type,
            @RequestParam(name = "source", required = false) String source,
            @RequestParam(name = "businessDate", required = false) String businessDate,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            HttpServletRequest request) {
        requirePage(page, size);
        rejectBlankParameters(request);
        return service.sourceFiles(type, source, businessDate, status, page, size);
    }

    @GetMapping("/job-runs")
    public SettlementJobRunPage jobRuns(
            @RequestParam(name = "jobType", required = false) String jobType,
            @RequestParam(name = "businessDate", required = false) String businessDate,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "triggeredBy", required = false) String triggeredBy,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        requirePage(page, size);
        return service.jobRuns(jobType, businessDate, status, triggeredBy, page, size);
    }

    @GetMapping("/job-runs/{id}")
    public SettlementJobRunView jobRun(@PathVariable("id") long id) {
        return service.jobRun(id);
    }

    @GetMapping("/issues")
    public SettlementIssuePage issues(
            @RequestParam(name = "stage", required = false) IssueStage stage,
            @RequestParam(name = "issueType", required = false) IssueType issueType,
            @RequestParam(name = "status", required = false) IssueStatus status,
            @RequestParam(name = "handling", required = false) IssueHandling handling,
            @RequestParam(name = "provider", required = false) String provider,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            HttpServletRequest request) {
        requirePage(page, size);
        // 빈 값(status=)은 enum 바인딩에서 생략과 구분되지 않으므로 원본 파라미터를 본다
        rejectBlankParameters(request);
        SettlementIssueFilter filter = new SettlementIssueFilter(stage, issueType, status, handling, provider,
                from == null ? null : OpsSettlementService.parseDate(from),
                to == null ? null : OpsSettlementService.parseDate(to));
        if (filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        return service.issues(filter, page, size);
    }

    @GetMapping("/issues/{id}")
    public SettlementIssueView issue(@PathVariable("id") long id) {
        return service.issue(id);
    }

    @GetMapping("/payout-groups")
    public PayoutGroupSummaryView.Listing payoutGroups(@RequestParam("provider") String provider,
            @RequestParam("businessDate") String businessDate) {
        return service.payoutGroups(provider, businessDate);
    }

    /** 그룹 ID에는 '/' 같은 문자가 들어갈 수 있어 경로가 아니라 질의 파라미터로 받는다. */
    @GetMapping("/payout-groups/detail")
    public PayoutGroupView payoutGroup(@RequestParam("provider") String provider,
            @RequestParam("payoutGroupId") String payoutGroupId) {
        return service.payoutGroup(provider, payoutGroupId);
    }

    /** offset(page * size)은 JPA가 받는 int 범위를 넘을 수 없다. 곱셈 전에 long으로 올린다. */
    static void requirePage(int page, int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE || (long) page * size > Integer.MAX_VALUE) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
    }

    private static void rejectBlankParameters(HttpServletRequest request) {
        for (String name : Collections.list(request.getParameterNames())) {
            for (String value : request.getParameterValues(name)) {
                if (value.isBlank()) {
                    throw new OpsException(OpsErrorCode.INVALID_REQUEST);
                }
            }
        }
    }
}
