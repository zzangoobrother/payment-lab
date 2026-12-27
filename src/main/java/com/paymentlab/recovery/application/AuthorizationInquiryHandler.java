package com.paymentlab.recovery.application;

import com.paymentlab.gateway.port.InquiryFailure;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.recovery.domain.ApplyFailure;
import com.paymentlab.recovery.domain.RecoveryTask;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** 승인 결과 조회 작업(INQUIRE_AUTHORIZATION) 처리기. 반영은 {@link RecoveryApplier}에 위임한다. */
@Component
public class AuthorizationInquiryHandler implements RecoveryHandler<InquiryResult> {

    private final PaymentGateway gateway;
    private final RecoveryApplier applier;

    public AuthorizationInquiryHandler(PaymentGateway gateway, RecoveryApplier applier) {
        this.gateway = gateway;
        this.applier = applier;
    }

    @Override
    public String taskType() {
        return RecoveryTask.INQUIRE_AUTHORIZATION;
    }

    @Override
    public InquiryResult inquire(ClaimedTask claimed) {
        return gateway.inquire(claimed.authorizationInquiry());
    }

    @Override
    public ProviderSignal signal(InquiryResult result) {
        if (result instanceof InquiryResult.Failed failed) {
            return failed.kind() == InquiryFailure.NO_RESPONSE ? ProviderSignal.NO_RESPONSE : ProviderSignal.UNCLEAR;
        }
        return ProviderSignal.ANSWERED;
    }

    @Override
    public Optional<ApplyFailure> apply(ClaimedTask claimed, InquiryResult result) {
        return applier.apply(claimed, result);
    }
}
