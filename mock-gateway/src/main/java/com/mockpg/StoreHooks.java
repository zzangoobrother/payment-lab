package com.mockpg;

import org.springframework.stereotype.Component;

/**
 * 테스트 동기화 지점. 운영에서는 아무것도 하지 않으며,
 * 테스트는 이 빈을 바꿔 끼워 INSERT 직전에 요청을 멈추고 재개한다.
 */
@Component
public class StoreHooks {

    /** 판정을 마친 뒤 INSERT 직전에 호출된다. */
    public void beforeInsert(String requestId, String status) {
    }

    /** 취소 판정에서 원거래 행 잠금을 시도하기 직전에 호출된다. */
    public void beforeOriginalLock(String cancelRequestId) {
    }

    /** 취소 판정에서 원거래 행을 잠근 직후에 호출된다. */
    public void afterOriginalLocked(String cancelRequestId) {
    }
}
