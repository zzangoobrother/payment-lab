package com.mockpg;

import java.time.Instant;
import java.util.Map;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 카드 전액 취소 요청 API. 판정은 저장소가 하고, 응답 지연 장애만 커밋 뒤 여기서 적용한다. */
@RestController
@RequestMapping("/v1/cancellations")
public class CancellationController {

    /**
     * 취소 요청 본문은 엄격하게 읽는다. 기본 변환은 소수·숫자 문자열을 정수로 잘라 받고 중복 키는 마지막 값을 쓰므로,
     * 원 승인액과 같아지는 잘못된 금액이 통과할 수 있다. 취소 API에만 적용하고 Mock 전역 설정은 바꾸지 않는다.
     */
    private static final JsonMapper STRICT_MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private record CancellationRequest(String cancelRequestId, String originalExtTxId, long amount,
            Instant requestedAt) {
    }

    /** 형식이 맞지 않으면 null이다. */
    private static CancellationRequest parse(String body) {
        JsonNode root;
        try {
            root = STRICT_MAPPER.readTree(body);
        } catch (JacksonException e) {
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode amount = root.get("amount");
        if (amount == null || !amount.isIntegralNumber() || !amount.canConvertToLong()) {
            return null;
        }
        Instant requestedAt = RequestedAtParser.parseOrNull(text(root, "requestedAt"));
        String cancelRequestId = text(root, "cancelRequestId");
        String originalExtTxId = text(root, "originalExtTxId");
        if (requestedAt == null || cancelRequestId == null || originalExtTxId == null) {
            return null;
        }
        return new CancellationRequest(cancelRequestId, originalExtTxId, amount.longValue(), requestedAt);
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && node.isString() ? node.stringValue() : null;
    }

    private final CancellationStore store;

    public CancellationController(CancellationStore store) {
        this.store = store;
    }

    @PostMapping
    public ResponseEntity<?> cancel(@RequestBody String body) throws InterruptedException {
        CancellationRequest request = parse(body);
        if (request == null || !validId(request.cancelRequestId()) || !validId(request.originalExtTxId())
                || request.amount() <= 0) {
            return ResponseEntity.badRequest().build();
        }
        CancellationStore.CancelDecision decision = store.cancel(
                request.cancelRequestId(), request.originalExtTxId(), request.amount(), request.requestedAt());
        return switch (decision) {
            case CancellationStore.Recorded recorded -> {
                // 결과를 커밋한 뒤 지연시켜, 취소 후 응답 유실 상황을 재현한다
                if (recorded.delayMillis() > 0) {
                    Thread.sleep(recorded.delayMillis());
                }
                yield ResponseEntity.ok(recorded.view());
            }
            case CancellationStore.Held held -> ResponseEntity.status(HttpStatus.ACCEPTED)
                    .body(Map.of("cancelRequestId", held.cancelRequestId(), "status", CancellationStore.PENDING));
            case CancellationStore.AlreadyCanceled a ->
                    ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "ALREADY_CANCELED"));
            case CancellationStore.RequestConflict c ->
                    ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "REQUEST_ID_CONFLICT"));
            case CancellationStore.Expired e ->
                    ResponseEntity.status(HttpStatus.GONE).body(Map.of("code", "CANCELLATION_WINDOW_EXPIRED"));
            case CancellationStore.Dropped d -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        };
    }

    private static boolean validId(String id) {
        return id != null && !id.isBlank() && id.length() <= AuthorizationStore.REQUEST_ID_MAX_LENGTH;
    }
}
