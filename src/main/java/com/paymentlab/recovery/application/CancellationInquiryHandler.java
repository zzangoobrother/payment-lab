package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryTask;
import java.util.Optional;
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
    public ProviderSignal signal(CancellationInquiryResult result) {
        if (result instanceof CancellationInquiryResult.Failed failed) {
            return failed.kind() == InquiryFailure.NO_RESPONSE ? ProviderSignal.NO_RESPONSE : ProviderSignal.UNCLEAR;
        }
        return ProviderSignal.ANSWERED;
    }

    @Override
    public Optional<ApplyFailure> apply(ClaimedTask claimed, CancellationInquiryResult result) {
        return applier.apply(claimed, result);
    }
}
