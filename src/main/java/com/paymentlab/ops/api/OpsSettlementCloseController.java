package com.paymentlab.ops.api;

import com.paymentlab.ops.application.AdjustmentView;
import com.paymentlab.ops.application.FeePolicyView;
import com.paymentlab.ops.application.OpsSettlementCloseService;
import com.paymentlab.ops.application.SettlementIssueView;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 영업일 마감 운영 API. 인증은 OpsAuthInterceptor가 먼저 처리한다. */
@RestController
@RequestMapping("/v1/ops/settlement")
public class OpsSettlementCloseController {

    private final OpsSettlementCloseService service;

    public OpsSettlementCloseController(OpsSettlementCloseService service) {
        this.service = service;
    }

    /** 새 버전은 201, 같은 내용의 재전송은 200이다. */
    @PostMapping("/fee-policies")
    public ResponseEntity<FeePolicyView> registerFeePolicy(@RequestBody FeePolicyRequest body,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        OpsSettlementCloseService.FeePolicyRegistration registration = service.registerFeePolicy(body.version(),
                body.effectiveFrom(), body.rates(), body.reason(), operatorId);
        return ResponseEntity.status(registration.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(registration.policy());
    }

    @PostMapping("/issues/{id}/close")
    public SettlementIssueView closeIssue(@PathVariable long id, @RequestBody IssueCloseRequest body,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        return service.closeIssue(id, body.reason(), body.adjustmentRef(), operatorId);
    }

    @PostMapping("/closes/{id}/abort")
    public OpsSettlementCloseService.AbortedClose abortClose(@PathVariable long id,
            @RequestBody CloseAbortRequest body,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        return service.abortClose(id, body.reason(), operatorId);
    }

    /** 새 조정은 201, 같은 내용의 재전송은 200이다. */
    @PostMapping("/adjustments")
    public ResponseEntity<AdjustmentView> recordAdjustment(@RequestBody AdjustmentRequest body,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        OpsSettlementCloseService.AdjustmentRecording recording = service.recordAdjustment(body.adjustmentRef(),
                body.provider(), body.payoutGroupId(), body.externalAcquisitionId(), body.amount(), body.reason(),
                operatorId);
        return ResponseEntity.status(recording.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(recording.adjustment());
    }

    @GetMapping("/adjustments")
    public AdjustmentView.Listing adjustments(
            @RequestParam(name = "provider", required = false) String provider,
            @RequestParam(name = "payoutGroupId", required = false) String payoutGroupId,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        OpsSettlementController.requirePage(page, size);
        return service.adjustments(provider, payoutGroupId, page, size);
    }

    @GetMapping("/fee-policies")
    public FeePolicyView.Listing feePolicies() {
        return service.feePolicies();
    }
}
