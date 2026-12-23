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
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 복구 작업 조회·재시도 운영 API. 인증은 OpsAuthInterceptor가 먼저 처리한다. */
@RestController
@RequestMapping("/v1/ops/recovery-tasks")
public class OpsRecoveryTaskController {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> TASK_TYPES = Set.of(RecoveryTask.INQUIRE_AUTHORIZATION,
            RecoveryTask.INQUIRE_CANCELLATION, RecoveryTask.SEND_COMPENSATION_CANCEL);

    /** MySQL DATETIME(6)가 저장할 수 있는 UTC 범위(양끝 포함). */
    private static final Instant MIN_DATETIME = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant MAX_DATETIME = Instant.parse("9999-12-31T23:59:59.999999Z");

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
            @RequestParam(name = "size", defaultValue = "20") int size,
            HttpServletRequest request) {
        // offset(page * size)은 JPA가 받는 int 범위를 넘을 수 없다. 곱셈 전에 long으로 올린다
        if (page < 0 || size < 1 || size > MAX_PAGE_SIZE || (long) page * size > Integer.MAX_VALUE
                || (type != null && !TASK_TYPES.contains(type))) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        // 바인딩 결과만으로는 생략과 빈 값(state=)을 구분할 수 없어 원본 파라미터를 본다
        rejectBlankParameter(request, "state");
        rejectBlankParameter(request, "outcome");
        Instant fromAt = parseInstant(from);
        Instant toAt = parseInstant(to);
        // from <= to 검증은 올림 전 원본 값으로 한다
        if (fromAt != null && toAt != null && fromAt.isAfter(toAt)) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        fromAt = roundUpToMicros(fromAt);
        toAt = roundUpToMicros(toAt);
        // 빈 값(state=)은 null 요소로 변환된다. EnumSet이 NPE를 내기 전에 거부한다
        if (states != null && states.contains(null)) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        Set<RecoveryTaskState> stateSet = states == null || states.isEmpty()
                ? Set.of() : EnumSet.copyOf(states);
        return service.list(new RecoveryTaskFilter(stateSet, type, outcome, fromAt, toAt), page, size);
    }

    @PostMapping("/{id}/retry")
    public RecoveryTaskView retry(@PathVariable("id") long id,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        return service.retry(id, operatorId);
    }

    private static void rejectBlankParameter(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null) {
            return;
        }
        for (String value : values) {
            if (value.isBlank()) {
                throw new OpsException(OpsErrorCode.INVALID_REQUEST);
            }
        }
    }

    /**
     * 저장 정밀도(DATETIME(6))가 마이크로초라 경계를 마이크로초로 올림한다. 올림하면 저장 가능한 값에 대해
     * from <= created_at < to 결과가 원본 경계와 같고, 절삭하면 경계 바로 뒤의 값이 잘못 포함·누락된다.
     * DATETIME(6) 범위를 벗어나면(올림 후 기준) 조회 전에 거부한다.
     */
    private static Instant roundUpToMicros(Instant value) {
        if (value == null) {
            return null;
        }
        Instant rounded = value.getNano() % 1_000 == 0
                ? value : value.truncatedTo(ChronoUnit.MICROS).plus(1, ChronoUnit.MICROS);
        if (rounded.isBefore(MIN_DATETIME) || rounded.isAfter(MAX_DATETIME)) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        return rounded;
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
