package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.adapter.GatewayCallTimer.Outcome;
import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationInquiryRequest;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.PaymentGateway;

/**
 * 결제사 호출 시간을 재는 래퍼. 회로 래퍼 안쪽에 두어 실제로 나간 호출만 잰다(설계 5.4).
 */
public class MeteredPaymentGateway implements PaymentGateway {

    private final PaymentGateway delegate;
    private final GatewayCallTimer timer;

    MeteredPaymentGateway(PaymentGateway delegate, GatewayCallTimer timer) {
        this.delegate = delegate;
        this.timer = timer;
    }

    @Override
    public GatewayResult authorize(AuthorizationRequest request) {
        return timer.time(request.provider(), "AUTHORIZE", () -> delegate.authorize(request),
                MeteredPaymentGateway::classify);
    }

    @Override
    public InquiryResult inquire(InquiryRequest request) {
        return timer.time(request.provider(), "INQUIRE_AUTHORIZATION", () -> delegate.inquire(request),
                MeteredPaymentGateway::classify);
    }

    @Override
    public CancelResult cancel(CancellationRequest request) {
        return timer.time(request.provider(), "CANCEL", () -> delegate.cancel(request),
                MeteredPaymentGateway::classify);
    }

    @Override
    public CancellationInquiryResult inquireCancellation(CancellationInquiryRequest request) {
        return timer.time(request.provider(), "INQUIRE_CANCELLATION", () -> delegate.inquireCancellation(request),
                MeteredPaymentGateway::classify);
    }

    private static Outcome classify(GatewayResult result) {
        return switch (result) {
            case GatewayResult.Approved approved -> Outcome.of("APPROVED");
            case GatewayResult.Declined declined -> Outcome.of("DECLINED");
            case GatewayResult.NotSent notSent -> new Outcome("NOT_SENT", notSent.reason().name());
            case GatewayResult.Unknown unknown -> new Outcome("UNKNOWN", unknown.reason());
        };
    }

    private static Outcome classify(InquiryResult result) {
        return switch (result) {
            case InquiryResult.Approved approved -> Outcome.of("APPROVED");
            case InquiryResult.Declined declined -> Outcome.of("DECLINED");
            case InquiryResult.NotFound notFound -> Outcome.of("NOT_FOUND");
            case InquiryResult.NotFoundFinal notFoundFinal -> Outcome.of("NOT_FOUND_FINAL");
            case InquiryResult.Pending pending -> Outcome.of("PENDING");
            case InquiryResult.Failed failed -> new Outcome("FAILED", failed.reason());
        };
    }

    private static Outcome classify(CancelResult result) {
        return switch (result) {
            case CancelResult.Canceled canceled -> Outcome.of("CANCELED");
            case CancelResult.Rejected rejected -> Outcome.of("REJECTED");
            case CancelResult.Unknown unknown -> new Outcome("UNKNOWN", unknown.reason());
        };
    }

    private static Outcome classify(CancellationInquiryResult result) {
        return switch (result) {
            case CancellationInquiryResult.Canceled canceled -> Outcome.of("CANCELED");
            case CancellationInquiryResult.Rejected rejected -> Outcome.of("REJECTED");
            case CancellationInquiryResult.NotFound notFound -> Outcome.of("NOT_FOUND");
            case CancellationInquiryResult.NotFoundFinal notFoundFinal -> Outcome.of("NOT_FOUND_FINAL");
            case CancellationInquiryResult.Pending pending -> Outcome.of("PENDING");
            case CancellationInquiryResult.Conflict conflict -> Outcome.of("CONFLICT");
            case CancellationInquiryResult.Failed failed -> new Outcome("FAILED", failed.reason());
        };
    }
}
