package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsOutboxService;
import com.paymentlab.ops.application.OutboxEventView;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 결제 이벤트 재전송 운영 API. 인증은 OpsAuthInterceptor가 먼저 처리한다. */
@RestController
@RequestMapping("/v1/ops/outbox-events")
public class OpsOutboxController {

    private final OpsOutboxService service;

    public OpsOutboxController(OpsOutboxService service) {
        this.service = service;
    }

    @PostMapping("/{id}/retry")
    public OutboxEventView retry(@PathVariable("id") long id,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        return service.retry(id, operatorId);
    }
}
