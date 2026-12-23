package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import com.paymentlab.ops.application.OpsException;
import com.paymentlab.ops.application.OpsPointService;
import com.paymentlab.point.application.EarnCommand;
import com.paymentlab.point.application.EarnResult;
import com.paymentlab.point.application.PointBalanceView;
import com.paymentlab.shared.money.Money;
import jakarta.validation.Valid;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 포인트 적립·잔액 조회 운영 API(설계 5.8). 인증은 OpsAuthInterceptor가 먼저 처리한다. */
@RestController
@RequestMapping("/v1/ops/points")
public class OpsPointController {

    /** MySQL DATETIME(6)가 저장할 수 있는 UTC 범위(양끝 포함). */
    private static final Instant MIN_DATETIME = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant MAX_DATETIME = Instant.parse("9999-12-31T23:59:59.999999999Z");

    private final OpsPointService service;

    public OpsPointController(OpsPointService service) {
        this.service = service;
    }

    @PostMapping("/earn")
    public ResponseEntity<EarnResult> earn(@Valid @RequestBody PointEarnRequest request,
            @RequestAttribute(OpsAuthInterceptor.OPERATOR_ATTRIBUTE) String operatorId) {
        EarnCommand command = new EarnCommand(request.memberId(), Money.won(request.amount()),
                parseExpiresAt(request.expiresAt()), request.earnRef());
        EarnResult result = service.earn(command, operatorId);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(result);
    }

    @GetMapping("/{memberId}")
    public PointBalanceView balance(@PathVariable("memberId") long memberId) {
        // 적립 본문의 memberId와 같은 계약(양수)
        if (memberId <= 0) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
        return service.balance(memberId);
    }

    private static Instant parseExpiresAt(String value) {
        try {
            Instant parsed = Instant.parse(value);
            if (parsed.isBefore(MIN_DATETIME) || parsed.isAfter(MAX_DATETIME)) {
                throw new OpsException(OpsErrorCode.INVALID_REQUEST);
            }
            return parsed;
        } catch (DateTimeParseException e) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        }
    }
}
