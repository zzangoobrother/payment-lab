package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancellationRequest;

/** 보상 취소 전송 직전 검증의 결과. Ready일 때만 전송할 수 있다. */
sealed interface SendPreparation {

    /** 검증을 통과했다. 요청은 잠근 행의 값으로 만든 것이다. */
    record Ready(CancellationRequest request) implements SendPreparation {
    }

    /** 검증에 실패했다. 전송하지 않는다. */
    record Rejected(RecoveryGuard.Discard discard) implements SendPreparation {
    }
}
