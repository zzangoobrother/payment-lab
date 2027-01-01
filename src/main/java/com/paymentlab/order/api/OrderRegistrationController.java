package com.paymentlab.order.api;

import com.paymentlab.order.OrderRegistration;
import com.paymentlab.order.OrderRegistrationService;
import com.paymentlab.shared.Channel;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * 주문 서비스가 부르는 주문 등록 API(Phase 6c 설계 5.2). 201은 새로 저장, 200은 같은 내용이 이미 있음이다.
 * 경로, 본문 크기, 형식의 검사는 주문 서비스의 주문 API와 같다.
 */
@RestController
@RequestMapping("/v1/internal/orders/{channel}/{orderRef}")
class OrderRegistrationController {

    /** 품목 100개를 모두 유니코드 이스케이프로 보내도 남는 크기. 넘으면 거절한다. */
    private static final int MAX_BODY_BYTES = 128 * 1024;
    private static final Pattern ORDER_REF = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final OrderRegistrationService registrations;
    private final JsonMapper jsonMapper;

    OrderRegistrationController(OrderRegistrationService registrations, JsonMapper jsonMapper) {
        this.registrations = registrations;
        this.jsonMapper = jsonMapper;
    }

    /** 본문은 원본 바이트로 읽어 한곳에서 검증한다. */
    @PutMapping
    ResponseEntity<ProblemDetail> register(@PathVariable("channel") String channel,
            @PathVariable("orderRef") String orderRef, HttpServletRequest request) throws IOException {
        Channel parsedChannel = channelOf(channel);
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (parsedChannel == null || !ORDER_REF.matcher(orderRef).matches() || body.length > MAX_BODY_BYTES
                || !isJson(request.getContentType())) {
            return respond(OrderRegistration.Rejected.Reason.INVALID_REQUEST);
        }
        boolean created = registrations.register(parsedChannel, orderRef, OrderRegistration.parse(body, jsonMapper));
        return ResponseEntity.status(created ? HttpStatus.CREATED : HttpStatus.OK).build();
    }

    @ExceptionHandler(OrderRegistration.Rejected.class)
    ResponseEntity<ProblemDetail> handleRejected(OrderRegistration.Rejected e) {
        return respond(e.reason());
    }

    /** 요청 값과 예외 원문은 본문에 넣지 않는다. */
    static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return body;
    }

    private static ResponseEntity<ProblemDetail> respond(OrderRegistration.Rejected.Reason reason) {
        ProblemDetail body = switch (reason) {
            case INVALID_REQUEST -> problem(HttpStatus.BAD_REQUEST, reason.name(), "요청 형식이 올바르지 않습니다");
            case AMOUNT_MISMATCH ->
                    problem(HttpStatus.UNPROCESSABLE_CONTENT, reason.name(), "품목 금액이 주문 금액과 맞지 않습니다");
            case ORDER_CONFLICT ->
                    problem(HttpStatus.CONFLICT, reason.name(), "같은 주문 번호나 등록 식별자가 다른 내용으로 이미 있습니다");
        };
        return ResponseEntity.status(body.getStatus()).body(body);
    }

    private static Channel channelOf(String channel) {
        for (Channel candidate : Channel.values()) {
            if (candidate.name().equals(channel)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isJson(String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            return MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException e) {
            return false;
        }
    }
}
