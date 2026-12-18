package com.mockpg;

import java.time.Instant;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 시계 조정 API. mockpg.admin.clock-control-enabled=true일 때만 등록되고, 꺼져 있으면 404다. */
@RestController
@RequestMapping("/admin/clock")
@ConditionalOnProperty(name = "mockpg.admin.clock-control-enabled", havingValue = "true")
public class ClockAdminController {

    public record ClockRequest(Instant instant) {
    }

    private final MockClock clock;

    public ClockAdminController(MockClock clock) {
        this.clock = clock;
    }

    @PutMapping
    public ResponseEntity<Void> fix(@RequestBody ClockRequest request) {
        if (request.instant() == null) {
            return ResponseEntity.badRequest().build();
        }
        clock.fix(request.instant());
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping
    public ResponseEntity<Void> clear() {
        clock.clear();
        return ResponseEntity.noContent().build();
    }
}
