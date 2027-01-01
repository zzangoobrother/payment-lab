package com.mockpg;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 취소 기록 조회. 기록이 없고 기한이 지났으면 GET도 행(tombstone 또는 CONFLICTED)을 남긴다.
 * 그래서 HEAD는 405로 막고 응답은 캐시하지 않는다.
 */
@RestController
@RequestMapping("/v1/cancellations")
public class CancellationInquiryController {

    private final CancellationStore store;

    public CancellationInquiryController(CancellationStore store) {
        this.store = store;
    }

    @GetMapping("/{cancelRequestId}")
    public ResponseEntity<CancellationStore.CancelView> inquire(
            @PathVariable("cancelRequestId") String cancelRequestId,
            @RequestParam("requestedAt") String requestedAt,
            @RequestParam("originalExtTxId") String originalExtTxId,
            HttpServletRequest request) {
        // 반복된 파라미터는 Spring이 쉼표로 합치므로, 합쳐진 값이 잘못된 행을 만들기 전에 원본 요청에서 걸러낸다
        if (!exactlyOnce(request, "requestedAt") || !exactlyOnce(request, "originalExtTxId")) {
            return ResponseEntity.badRequest().build();
        }
        Instant parsed = RequestedAtParser.parseOrNull(requestedAt);
        if (parsed == null || !validId(cancelRequestId) || !validId(originalExtTxId)) {
            return ResponseEntity.badRequest().build();
        }
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(store.inquire(cancelRequestId, originalExtTxId, parsed));
        } catch (CancellationStore.OriginalMismatchException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    /** HEAD가 GET 경로로 들어가 행을 만들지 못하게 막는다. */
    @RequestMapping(value = "/{cancelRequestId}", method = RequestMethod.HEAD)
    public ResponseEntity<Void> rejectHead() {
        return ResponseEntity.status(405).header(HttpHeaders.ALLOW, HttpMethod.GET.name()).build();
    }

    private static boolean exactlyOnce(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        return values != null && values.length == 1;
    }

    private static boolean validId(String id) {
        return id != null && !id.isBlank() && id.length() <= AuthorizationStore.REQUEST_ID_MAX_LENGTH;
    }
}
