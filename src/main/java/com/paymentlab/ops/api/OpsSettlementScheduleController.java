package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsSettlementScheduleService;
import com.paymentlab.ops.application.ScheduleDayDetailView;
import com.paymentlab.ops.application.ScheduleDayPage;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 일별 체인의 영업일 조회 운영 API. 영업일 행을 바꾸는 API는 없다. 인증은 OpsAuthInterceptor가 먼저 처리한다. */
@RestController
@RequestMapping("/v1/ops/settlement/schedule")
public class OpsSettlementScheduleController {

    private final OpsSettlementScheduleService service;

    public OpsSettlementScheduleController(OpsSettlementScheduleService service) {
        this.service = service;
    }

    @GetMapping("/days")
    public ScheduleDayPage days(
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size,
            HttpServletRequest request) {
        OpsSettlementController.requirePage(page, size);
        OpsSettlementController.rejectBlankParameters(request);
        return service.days(status, from, to, page, size);
    }

    @GetMapping("/days/{businessDate}")
    public ScheduleDayDetailView day(@PathVariable("businessDate") String businessDate) {
        return service.day(businessDate);
    }
}
