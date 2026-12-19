package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import com.paymentlab.ops.application.OpsException;
import com.paymentlab.ops.application.OpsRecoveryTaskService;
import com.paymentlab.ops.application.RecoveryTaskFilter;
import com.paymentlab.ops.application.RecoveryTaskPage;
import com.paymentlab.ops.application.RecoveryTaskView;
import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTask;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 복구 작업 조회·재시도 운영 API. 인증은 OpsAuthInterceptor가 먼저 처리한다. */
@RestController
@RequestMapping("/v1/ops/recovery-tasks")
public class OpsRecoveryTaskController {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> TASK_TYPES =
            Set.of(RecoveryTask.INQUIRE_AUTHORIZATION, RecoveryTask.INQUIRE_CANCELLATION);

    private final OpsRecoveryTaskService service;

    public OpsRecoveryTaskController(OpsRecoveryTaskService service) {
        this.service = service;
    }

    @GetMapping
    public RecoveryTaskPage list(
            @RequestParam(name = "state", required = false) List<RecoveryTaskState> states,
            @RequestParam(name = "type", required = false) String type,
            @RequestParam(name = "outcome", required = false) RecoveryOutcome outcome,
            @RequestParam(name = "from", required = false) String from,
            @RequestParam(name = "to", required = false) String to,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE || (type != null && !TASK_TYPES.contains(type))) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        Instant fromAt = parseInstant(from);
        Instant toAt = parseInstant(to);
        if (fromAt != null && toAt != null && fromAt.isAfter(toAt)) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        Set<RecoveryTaskState> stateSet = states == null || states.isEmpty()
                ? Set.of() : EnumSet.copyOf(states);
        return service.list(new RecoveryTaskFilter(stateSet, type, outcome, fromAt, toAt), page, size);
    }

    @PostMapping("/{id}/retry")
    public RecoveryTaskView retry(@PathVariable("id") long id,
            @RequestHeader(OpsAuthInterceptor.OPERATOR_HEADER) String operatorId) {
        return service.retry(id, operatorId);
    }

    private static Instant parseInstant(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
    }
}
