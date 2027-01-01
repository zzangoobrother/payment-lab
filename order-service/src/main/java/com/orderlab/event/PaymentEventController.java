package com.orderlab.event;

import com.orderlab.web.ProblemException;
import com.orderlab.web.Problems;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
class PaymentEventController {

    /** 결제의 취소 품목이 많을 수 있어 주문 등록보다 크게 둔다. 넘으면 거절한다. */
    private static final int MAX_BODY_BYTES = 1024 * 1024;

    private final PaymentEventService events;
    private final JsonMapper jsonMapper;

    PaymentEventController(PaymentEventService events, JsonMapper jsonMapper) {
        this.events = events;
        this.jsonMapper = jsonMapper;
    }

    /** 반영과 중복 모두 200 빈 본문이다. 해시는 해석한 값이 아니라 받은 바이트로 구한다. */
    @PostMapping("/v1/payment-events")
    void receive(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES || !isJson(request.getContentType())) {
            throw new ProblemException(Problems.Code.INVALID_EVENT);
        }
        byte[] sha256 = sha256(body);
        events.receive(PaymentEvent.parse(body, jsonMapper), sha256);
    }

    private static byte[] sha256(byte[] body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(body);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
