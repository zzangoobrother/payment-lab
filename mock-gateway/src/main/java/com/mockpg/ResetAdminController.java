package com.mockpg;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 승인·취소·매입 기록 초기화 API. 승인·취소 판정, 매입 접수, 지급 그룹과 닫힌 영업일, 취소·매입 장애 예약을 모두 지우므로 mockpg.admin.reset-enabled=true일 때만 등록된다.
 * 꺼져 있으면(기본) 404이며, 테스트 환경에서만 명시적으로 켠다.
 */
@RestController
@RequestMapping("/admin/reset")
@ConditionalOnProperty(name = "mockpg.admin.reset-enabled", havingValue = "true")
public class ResetAdminController {

    private final AuthorizationStore store;
    private final CancellationStore cancellationStore;

    private final AcquisitionStore acquisitionStore;
    private final AcquisitionFaults acquisitionFaults;
    private final PayoutStore payoutStore;

    public ResetAdminController(AuthorizationStore store, CancellationStore cancellationStore,
            AcquisitionStore acquisitionStore, AcquisitionFaults acquisitionFaults,
            PayoutStore payoutStore) {
        this.payoutStore = payoutStore;
        this.acquisitionFaults = acquisitionFaults;
        this.acquisitionStore = acquisitionStore;
        this.store = store;
        this.cancellationStore = cancellationStore;
    }

    @PostMapping
    public ResponseEntity<Void> reset() {
        store.reset();
        cancellationStore.reset();
        acquisitionStore.reset();
        acquisitionFaults.clear();
        payoutStore.reset();
        return ResponseEntity.noContent().build();
    }
}
