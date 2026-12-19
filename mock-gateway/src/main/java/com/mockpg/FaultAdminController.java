package com.mockpg;

import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 취소 장애 주입 API. mockpg.admin.fault-injection-enabled=true일 때만 등록되고, 꺼져 있으면(기본) 404다.
 */
@RestController
@RequestMapping("/admin/cancellation-faults")
@ConditionalOnProperty(name = "mockpg.admin.fault-injection-enabled", havingValue = "true")
public class FaultAdminController {

    public record FaultRequest(String originalExtTxId, String action, long delayMillis) {
    }

    public record ReleaseRequest(String cancelRequestId) {
    }

    private final CancellationFaults faults;
    private final CancellationStore store;

    public FaultAdminController(CancellationFaults faults, CancellationStore store) {
        this.faults = faults;
        this.store = store;
    }

    @PostMapping
    public ResponseEntity<Void> arm(@RequestBody FaultRequest request) {
        if (request.originalExtTxId() == null || request.originalExtTxId().isBlank()
                || request.action() == null || request.delayMillis() < 0) {
            return ResponseEntity.badRequest().build();
        }
        CancellationFaults.Action action;
        try {
            action = CancellationFaults.Action.valueOf(request.action());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
        faults.arm(request.originalExtTxId(), new CancellationFaults.Fault(action, request.delayMillis()));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/release")
    public ResponseEntity<Map<String, String>> release(@RequestBody ReleaseRequest request) {
        if (request.cancelRequestId() == null || request.cancelRequestId().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(Map.of("status", store.release(request.cancelRequestId()).status()));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Void> handleNotFound() {
        return ResponseEntity.notFound().build();
    }
}
