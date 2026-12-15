package com.paymentlab.payment.api;

import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.application.PaymentQuery;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.application.PaymentView;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.shared.money.Money;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 결제 생성·조회 API. 요청을 PayCommand로, PayOutcome을 응답 코드로 바꾸는 일만 한다.
 * PaymentService.pay는 트랜잭션 밖에서 호출되어야 하므로 이 클래스에 @Transactional을 두지 않는다.
 */
@RestController
@RequestMapping("/v1/payments")
public class PaymentController {

    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 100;

    private final PaymentService paymentService;
    private final PaymentQuery paymentQuery;

    public PaymentController(PaymentService paymentService, PaymentQuery paymentQuery) {
        this.paymentService = paymentService;
        this.paymentQuery = paymentQuery;
    }

    @PostMapping
    public ResponseEntity<PaymentView> pay(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody PaymentRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new PaymentException(PaymentErrorCode.IDEMPOTENCY_KEY_REQUIRED,
                    "Idempotency-Key 헤더가 필요합니다");
        }
        if (idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new PaymentException(PaymentErrorCode.INVALID_REQUEST,
                    "Idempotency-Key는 " + MAX_IDEMPOTENCY_KEY_LENGTH + "자 이하여야 합니다");
        }
        PayOutcome outcome = paymentService.pay(toCommand(idempotencyKey, request));
        return ResponseEntity.status(statusOf(outcome)).body(outcome.view());
    }

    @GetMapping("/{id}")
    public PaymentView get(@PathVariable long id) {
        return paymentQuery.view(id);
    }

    private static PayCommand toCommand(String idempotencyKey, PaymentRequest request) {
        return new PayCommand(idempotencyKey, request.orderRef(), request.channel(),
                request.legs().stream()
                        .map(leg -> new LegSpec(leg.method(), Money.won(leg.amount())))
                        .toList(),
                request.authToken());
    }

    /** 비최종은 202, 최종은 새 결제면 201·재생이면 200. */
    private static HttpStatus statusOf(PayOutcome outcome) {
        if (!outcome.view().status().isFinal()) {
            return HttpStatus.ACCEPTED;
        }
        return outcome.created() ? HttpStatus.CREATED : HttpStatus.OK;
    }
}
