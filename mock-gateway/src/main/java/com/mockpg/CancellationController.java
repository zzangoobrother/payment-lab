package com.mockpg;

import java.time.Instant;
import java.util.Map;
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

    public record CancellationRequest(String cancelRequestId, String originalExtTxId, long amount,
            String requestedAt) {
    }

    private final CancellationStore store;

    public CancellationController(CancellationStore store) {
        this.store = store;
    }

    @PostMapping
    public ResponseEntity<?> cancel(@RequestBody CancellationRequest request) throws InterruptedException {
        Instant requestedAt = RequestedAtParser.parseOrNull(request.requestedAt());
        if (!validId(request.cancelRequestId()) || !validId(request.originalExtTxId())
                || request.amount() <= 0 || requestedAt == null) {
            return ResponseEntity.badRequest().build();
        }
        CancellationStore.CancelDecision decision = store.cancel(
                request.cancelRequestId(), request.originalExtTxId(), request.amount(), requestedAt);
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
