package com.mockpg;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 승인 기록 초기화 API. 승인과 미처리 판정을 모두 지우므로 mockpg.admin.reset-enabled=true일 때만 등록된다.
 * 꺼져 있으면(기본) 404이며, 테스트 환경에서만 명시적으로 켠다.
 */
@RestController
@RequestMapping("/admin/reset")
@ConditionalOnProperty(name = "mockpg.admin.reset-enabled", havingValue = "true")
public class ResetAdminController {

    private final AuthorizationStore store;

    public ResetAdminController(AuthorizationStore store) {
        this.store = store;
    }

    @PostMapping
    public ResponseEntity<Void> reset() {
        store.reset();
        return ResponseEntity.noContent().build();
    }
}
