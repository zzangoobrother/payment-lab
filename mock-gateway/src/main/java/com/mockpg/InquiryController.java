package com.mockpg;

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
 * 승인 기록 조회. 응답 유실·타임아웃 뒤 앱이 승인 여부를 확정하는 데 쓴다.
 * 기록이 없고 기한이 지났으면 GET도 NOT_PROCESSED 행을 남긴다(상태를 바꾸는 GET).
 * 그래서 HEAD는 405로 막고 응답은 캐시하지 않는다.
 */
@RestController
@RequestMapping("/v1/authorizations")
public class InquiryController {

    private final AuthorizationStore store;

    public InquiryController(AuthorizationStore store) {
        this.store = store;
    }

    @GetMapping("/{requestId}")
    public ResponseEntity<AuthorizationStore.InquiryView> inquire(
            @PathVariable("requestId") String requestId, @RequestParam("requestedAt") String requestedAt) {
        Instant parsed = RequestedAtParser.parseOrNull(requestedAt);
        if (parsed == null || requestId.isBlank() || requestId.length() > AuthorizationStore.REQUEST_ID_MAX_LENGTH) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(store.inquire(requestId, parsed));
    }

    /** HEAD가 GET 경로로 들어가 미처리 기록을 만들지 못하게 막는다. */
    @RequestMapping(value = "/{requestId}", method = RequestMethod.HEAD)
    public ResponseEntity<Void> rejectHead() {
        return ResponseEntity.status(405).header(HttpHeaders.ALLOW, HttpMethod.GET.name()).build();
    }
}
