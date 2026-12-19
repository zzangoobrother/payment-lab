package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.recovery.domain.RecoveryTask;
import org.springframework.stereotype.Component;

/** 취소 결과 조회 작업(INQUIRE_CANCELLATION) 처리기. 반영은 {@link CancellationRecoveryApplier}에 위임한다. */
@Component
public class CancellationInquiryHandler implements RecoveryHandler<CancellationInquiryResult> {

    private final PaymentGateway gateway;
    private final CancellationRecoveryApplier applier;

    public CancellationInquiryHandler(PaymentGateway gateway, CancellationRecoveryApplier applier) {
        this.gateway = gateway;
        this.applier = applier;
    }

    @Override
    public String taskType() {
        return RecoveryTask.INQUIRE_CANCELLATION;
    }

    @Override
    public CancellationInquiryResult inquire(ClaimedTask claimed) {
        return gateway.inquireCancellation(claimed.cancellationInquiry());
    }

    @Override
    public void apply(ClaimedTask claimed, CancellationInquiryResult result) {
        applier.apply(claimed, result);
    }
}
