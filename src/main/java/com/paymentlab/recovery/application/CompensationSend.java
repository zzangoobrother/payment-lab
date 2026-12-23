package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationRequest;

/** 보상 취소 전송 작업의 실행 결과. */
sealed interface CompensationSend {

    /** 전송했고 결과를 받았다(미확정 포함). */
    record Sent(CancellationRequest request, CancelResult result) implements CompensationSend {
    }

    /** 검증에 걸려 전송하지 않았다. */
    record Skipped(RecoveryGuard.Discard discard) implements CompensationSend {
    }
}
