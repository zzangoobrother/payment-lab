package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.adapter.GatewayCallTimer.Outcome;
import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import java.time.LocalDate;

/** 정산 포트의 결제사 호출 시간을 재는 래퍼(설계 5.4). */
public class MeteredSettlementGateway implements SettlementGateway {

    private final SettlementGateway delegate;
    private final GatewayCallTimer timer;

    MeteredSettlementGateway(SettlementGateway delegate, GatewayCallTimer timer) {
        this.delegate = delegate;
        this.timer = timer;
    }

    @Override
    public AcquisitionSubmitResult submit(AcquisitionSubmission submission) {
        return timer.time(submission.provider(), "SUBMIT_ACQUISITION", () -> delegate.submit(submission),
                MeteredSettlementGateway::classify);
    }

    @Override
    public SettlementFileResult download(String provider, String fileType, LocalDate businessDate, long maxBytes) {
        return timer.time(provider, "DOWNLOAD_FILE",
                () -> delegate.download(provider, fileType, businessDate, maxBytes),
                MeteredSettlementGateway::classify);
    }

    private static Outcome classify(AcquisitionSubmitResult result) {
        return switch (result) {
            case AcquisitionSubmitResult.Accepted accepted -> Outcome.of("ACCEPTED");
            case AcquisitionSubmitResult.Rejected rejected -> Outcome.of("REJECTED");
            case AcquisitionSubmitResult.Unknown unknown -> new Outcome("UNKNOWN", unknown.reason());
        };
    }

    private static Outcome classify(SettlementFileResult result) {
        return switch (result) {
            case SettlementFileResult.Downloaded downloaded -> Outcome.of("DOWNLOADED");
            case SettlementFileResult.TooLarge tooLarge -> Outcome.of("TOO_LARGE");
            case SettlementFileResult.Unavailable unavailable -> new Outcome("UNAVAILABLE", unavailable.reason());
        };
    }
}
