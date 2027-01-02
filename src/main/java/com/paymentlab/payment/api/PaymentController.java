package com.paymentlab.payment.api;

import com.paymentlab.payment.application.Caller;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.application.PaymentQuery;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.application.PaymentView;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.shared.money.Money;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * 결제 생성·조회 API. 요청을 PayCommand로, PayOutcome을 응답 코드로 바꾸는 일만 한다.
 * PaymentService.pay는 트랜잭션 밖에서 호출되어야 하므로 이 클래스에 @Transactional을 두지 않는다.
 */
@RestController
@RequestMapping("/v1/payments")
public class PaymentController {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 100;

    private final PaymentService paymentService;
    private final CancelService cancelService;
    private final PaymentQuery paymentQuery;
    private final JsonMapper jsonMapper;

    public PaymentController(PaymentService paymentService, CancelService cancelService,
            PaymentQuery paymentQuery, JsonMapper jsonMapper) {
        this.paymentService = paymentService;
        this.cancelService = cancelService;
        this.paymentQuery = paymentQuery;
        this.jsonMapper = jsonMapper;
    }

    @PostMapping
    public ResponseEntity<PaymentView> pay(
            @RequestAttribute(ClientAuthInterceptor.CALLER_ATTRIBUTE) Caller caller,
            HttpServletRequest servletRequest,
            @Valid @RequestBody PaymentRequest request) {
        String idempotencyKey = idempotencyKeyOf(servletRequest);
        PayOutcome outcome = paymentService.pay(toCommand(caller, idempotencyKey, request));
        return ResponseEntity.status(statusOf(outcome)).body(outcome.view());
    }

    /**
     * 취소. 본문이 없으면 남은 것 전부를, 있으면 그 품목만 취소한다.
     * 완료 200, 진행 중 202, 결제사 거절은 422(CANCEL_REJECTED)로 응답한다.
     */
    @PostMapping("/{id}/cancel")
    public ResponseEntity<PaymentView> cancel(@PathVariable("id") long id,
            @RequestAttribute(ClientAuthInterceptor.CALLER_ATTRIBUTE) Caller caller,
            HttpServletRequest servletRequest) throws IOException {
        String idempotencyKey = idempotencyKeyOf(servletRequest);
        List<String> itemRefs = CancelRequest.itemRefsOf(servletRequest, jsonMapper);
        CancelOutcome outcome = cancelService.cancel(new CancelCommand(caller, idempotencyKey, id, itemRefs));
        return switch (outcome.kind()) {
            case CANCELED -> ResponseEntity.ok(outcome.view());
            case IN_PROGRESS -> ResponseEntity.accepted().body(outcome.view());
            // 결제사 거절 코드는 응답에 넣지 않는다
            case REJECTED -> throw new PaymentException(PaymentErrorCode.CANCEL_REJECTED,
                    "결제사가 취소를 거절했습니다");
        };
    }

    @GetMapping("/{id}")
    public PaymentView get(@PathVariable("id") long id,
            @RequestAttribute(ClientAuthInterceptor.CALLER_ATTRIBUTE) Caller caller) {
        return paymentQuery.viewOwnedBy(caller, id);
    }

    /**
     * Idempotency-Key를 정확히 한 번 온 헤더 값으로 읽는다. String 바인딩은 중복 헤더를 "a,b"로 합쳐 버리므로
     * 원본 값 목록을 받아 2개 이상이면 거절한다. 단일 헤더 값 안의 쉼표는 그대로 둔다.
     * 핸들러 인자로 HttpHeaders를 받지 않는다. Spring MVC는 TRACE에서 인자를 문자열로 남기는데
     * HttpHeaders는 X-Client-Token까지 값 그대로 찍는다.
     */
    private static String idempotencyKeyOf(HttpServletRequest request) {
        List<String> values = Collections.list(request.getHeaders(IDEMPOTENCY_KEY_HEADER));
        if (values.size() > 1) {
            throw new PaymentException(PaymentErrorCode.INVALID_REQUEST,
                    "Idempotency-Key 헤더는 한 번만 보낼 수 있습니다");
        }
        String idempotencyKey = values.isEmpty() ? null : values.get(0);
        requireValidIdempotencyKey(idempotencyKey);
        return idempotencyKey;
    }

    private static void requireValidIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new PaymentException(PaymentErrorCode.IDEMPOTENCY_KEY_REQUIRED,
                    "Idempotency-Key 헤더가 필요합니다");
        }
        if (idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new PaymentException(PaymentErrorCode.INVALID_REQUEST,
                    "Idempotency-Key는 " + MAX_IDEMPOTENCY_KEY_LENGTH + "자 이하여야 합니다");
        }
    }

    private static PayCommand toCommand(Caller caller, String idempotencyKey, PaymentRequest request) {
        return new PayCommand(caller, idempotencyKey, request.orderRef(), request.channel(),
                request.legs().stream()
                        .map(leg -> new LegSpec(leg.method(), Money.won(leg.amount())))
                        .toList(),
                request.authToken(), request.cardGroup());
    }

    /** 비최종은 202, 최종은 새 결제면 201·재생이면 200. */
    private static HttpStatus statusOf(PayOutcome outcome) {
        if (!outcome.view().status().isFinal()) {
            return HttpStatus.ACCEPTED;
        }
        return outcome.created() ? HttpStatus.CREATED : HttpStatus.OK;
    }
}
