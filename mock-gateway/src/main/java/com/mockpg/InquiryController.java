package com.mockpg;

import java.time.Instant;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 승인 기록 조회. 응답 유실·타임아웃 뒤 앱이 승인 여부를 확정하는 데 쓴다. */
@RestController
@RequestMapping("/v1/authorizations")
public class InquiryController {

    private final AuthorizationStore store;

    public InquiryController(AuthorizationStore store) {
        this.store = store;
    }

    @GetMapping("/{requestId}")
    public ResponseEntity<AuthorizationStore.InquiryView> inquire(
            @PathVariable String requestId, @RequestParam Instant requestedAt) {
        if (requestId.isBlank() || requestId.length() > AuthorizationStore.REQUEST_ID_MAX_LENGTH) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(store.inquire(requestId, requestedAt));
    }
}
