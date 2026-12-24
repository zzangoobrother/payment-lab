package com.mockpg;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 매입 장애 주입 API. mockpg.admin.fault-injection-enabled=true일 때만 등록되고, 꺼져 있으면(기본) 404다.
 */
@RestController
@RequestMapping("/admin/acquisition-faults")
@ConditionalOnProperty(name = "mockpg.admin.fault-injection-enabled", havingValue = "true")
public class AcquisitionFaultAdminController {

    static final long MAX_DELAY_DAYS = 30;

    public record FaultRequest(String requestId, String action, Long value) {
    }

    private final AcquisitionFaults faults;

    public AcquisitionFaultAdminController(AcquisitionFaults faults) {
        this.faults = faults;
    }

    @PostMapping
    public ResponseEntity<Void> arm(@RequestBody FaultRequest request) {
        if (request.requestId() == null || request.requestId().isBlank()
                || request.requestId().length() > AuthorizationStore.REQUEST_ID_MAX_LENGTH
                || request.action() == null) {
            return ResponseEntity.badRequest().build();
        }
        AcquisitionFaults.Action action;
        try {
            action = AcquisitionFaults.Action.valueOf(request.action());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
        Long value = request.value();
        boolean valid = switch (action) {
            case DELAY_RESPONSE -> value != null && value >= 0 && value <= FaultAdminController.MAX_DELAY_MILLIS;
            case DELAY -> value != null && value >= 1 && value <= MAX_DELAY_DAYS;
            case DROP, REJECT -> true;
        };
        if (!valid) {
            return ResponseEntity.badRequest().build();
        }
        faults.arm(request.requestId(), new AcquisitionFaults.Fault(action, value == null ? 0 : value));
        return ResponseEntity.noContent().build();
    }
}
