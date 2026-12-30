package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationInquiryRequest;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.gateway.port.SettlementFileResult;
import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.gateway.routing.ResilienceProperties;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.MeterProbe;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.pause.PauseDetector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 결제사 호출 타이머(설계 5.4). 위임 대상은 가짜이고 태그 값만 본다. */
class MeteredGatewayTest {

    private static final String CALLS = "payment.gateway.calls";
    private static final Instant NOW = Instant.parse("2026-12-18T00:00:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final AuthorizationRequest AUTHORIZE =
            new AuthorizationRequest("A", "r-1", Money.won(1000), "mock-token-1", NOW, Channel.ONLINE);
    private static final InquiryRequest INQUIRY = new InquiryRequest("A", "r-1", NOW);
    private static final CancellationRequest CANCEL =
            new CancellationRequest("A", "c-1", "A-1", Money.won(1000), NOW);
    private static final CancellationInquiryRequest CANCEL_INQUIRY =
            new CancellationInquiryRequest("A", "c-1", "A-1", NOW);
    private static final AcquisitionSubmission PURCHASE =
            new AcquisitionSubmission("A", "ACQ-1", "PURCHASE", "A-1", null, 1000, "M-1", DAY);

    private final PaymentGateway payments = mock(PaymentGateway.class);
    private final SettlementGateway settlements = mock(SettlementGateway.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private MeteredPaymentGateway metered(MeterRegistry target) {
        return new MeteredPaymentGateway(payments, new GatewayCallTimer(target));
    }

    private MeteredSettlementGateway meteredSettlement(MeterRegistry target) {
        return new MeteredSettlementGateway(settlements, new GatewayCallTimer(target));
    }

    @Test
    void recordsOutcomeAndReasonPerOperation() {
        MeteredPaymentGateway gateway = metered(registry);
        MeteredSettlementGateway settlement = meteredSettlement(registry);

        for (GatewayResult result : List.of(new GatewayResult.Approved("A-1"), new GatewayResult.Declined("D"),
                new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED), new GatewayResult.Unknown("EMPTY_BODY"))) {
            when(payments.authorize(AUTHORIZE)).thenReturn(result);
            assertThat(gateway.authorize(AUTHORIZE)).isSameAs(result);
        }
        for (InquiryResult result : List.of(new InquiryResult.Approved("A-1", Money.won(1)),
                new InquiryResult.Declined("D", Money.won(1)), new InquiryResult.NotFound(),
                new InquiryResult.NotFoundFinal(), new InquiryResult.Pending(),
                new InquiryResult.Failed("MALFORMED_BODY"))) {
            when(payments.inquire(INQUIRY)).thenReturn(result);
            assertThat(gateway.inquire(INQUIRY)).isSameAs(result);
        }
        for (CancelResult result : List.of(new CancelResult.Canceled("AC-1", Money.won(1)),
                new CancelResult.Rejected("R", Money.won(1)), new CancelResult.Unknown("RESPONSE_TIMEOUT"))) {
            when(payments.cancel(CANCEL)).thenReturn(result);
            assertThat(gateway.cancel(CANCEL)).isSameAs(result);
        }
        for (CancellationInquiryResult result : List.of(
                new CancellationInquiryResult.Canceled("AC-1", Money.won(1)),
                new CancellationInquiryResult.Rejected("R", Money.won(1)), new CancellationInquiryResult.NotFound(),
                new CancellationInquiryResult.NotFoundFinal(), new CancellationInquiryResult.Pending(),
                new CancellationInquiryResult.Conflict(),
                new CancellationInquiryResult.Failed("UNEXPECTED_HTTP_STATUS"))) {
            when(payments.inquireCancellation(CANCEL_INQUIRY)).thenReturn(result);
            assertThat(gateway.inquireCancellation(CANCEL_INQUIRY)).isSameAs(result);
        }
        for (AcquisitionSubmitResult result : List.of(new AcquisitionSubmitResult.Accepted(DAY),
                new AcquisitionSubmitResult.Rejected("R"),
                new AcquisitionSubmitResult.Unknown("COMMUNICATION_ERROR", true))) {
            when(settlements.submit(PURCHASE)).thenReturn(result);
            assertThat(settlement.submit(PURCHASE)).isSameAs(result);
        }
        for (SettlementFileResult result : List.of(new SettlementFileResult.Downloaded(new byte[0]),
                new SettlementFileResult.TooLarge(),
                new SettlementFileResult.Unavailable("INVALID_CONTENT_TYPE"))) {
            when(settlements.download("A", "transactions", DAY, 8)).thenReturn(result);
            assertThat(settlement.download("A", "transactions", DAY, 8)).isSameAs(result);
        }

        assertThat(recorded()).containsExactlyInAnyOrder(
                "AUTHORIZE/APPROVED/NONE", "AUTHORIZE/DECLINED/NONE", "AUTHORIZE/NOT_SENT/CONNECT_FAILED",
                "AUTHORIZE/UNKNOWN/EMPTY_BODY",
                "INQUIRE_AUTHORIZATION/APPROVED/NONE", "INQUIRE_AUTHORIZATION/DECLINED/NONE",
                "INQUIRE_AUTHORIZATION/NOT_FOUND/NONE", "INQUIRE_AUTHORIZATION/NOT_FOUND_FINAL/NONE",
                "INQUIRE_AUTHORIZATION/PENDING/NONE", "INQUIRE_AUTHORIZATION/FAILED/MALFORMED_BODY",
                "CANCEL/CANCELED/NONE", "CANCEL/REJECTED/NONE", "CANCEL/UNKNOWN/RESPONSE_TIMEOUT",
                "INQUIRE_CANCELLATION/CANCELED/NONE", "INQUIRE_CANCELLATION/REJECTED/NONE",
                "INQUIRE_CANCELLATION/NOT_FOUND/NONE", "INQUIRE_CANCELLATION/NOT_FOUND_FINAL/NONE",
                "INQUIRE_CANCELLATION/PENDING/NONE", "INQUIRE_CANCELLATION/CONFLICT/NONE",
                "INQUIRE_CANCELLATION/FAILED/UNEXPECTED_HTTP_STATUS",
                "SUBMIT_ACQUISITION/ACCEPTED/NONE", "SUBMIT_ACQUISITION/REJECTED/NONE",
                "SUBMIT_ACQUISITION/UNKNOWN/COMMUNICATION_ERROR",
                "DOWNLOAD_FILE/DOWNLOADED/NONE", "DOWNLOAD_FILE/TOO_LARGE/NONE",
                "DOWNLOAD_FILE/UNAVAILABLE/INVALID_CONTENT_TYPE");
    }

    /** 남은 타이머를 {@code operation/outcome/reason}으로 읽는다. 모두 결제사 A의 한 건이어야 한다. */
    private List<String> recorded() {
        return registry.find(CALLS).timers().stream().map(timer -> {
            Meter.Id id = timer.getId();
            assertThat(id.getTag("provider")).isEqualTo("A");
            assertThat(timer.count()).isEqualTo(1);
            return String.join("/", id.getTag("operation"), id.getTag("outcome"), id.getTag("reason"));
        }).toList();
    }

    @Test
    void neverExposesProviderCodes() {
        when(payments.authorize(AUTHORIZE)).thenReturn(new GatewayResult.Declined("SECRET-1"));
        when(payments.cancel(CANCEL)).thenReturn(new CancelResult.Rejected("SECRET-2", Money.won(1)));

        metered(registry).authorize(AUTHORIZE);
        metered(registry).cancel(CANCEL);

        assertThat(registry.getMeters()).isNotEmpty()
                .flatExtracting(meter -> meter.getId().getTags())
                .extracting(Tag::getValue)
                .noneMatch(value -> value.contains("SECRET"));
    }

    @Test
    void exceptionIsRecordedAndRethrown() {
        IllegalStateException failure = new IllegalStateException("버그");
        when(payments.authorize(any())).thenThrow(failure);

        Throwable thrown = catchThrowable(() -> metered(registry).authorize(AUTHORIZE));

        assertThat(thrown).isSameAs(failure);
        assertThat(MeterProbe.timerCount(registry, CALLS, "provider", "A", "operation", "AUTHORIZE",
                "outcome", "EXCEPTION", "reason", "NONE")).isEqualTo(1);
    }

    @Test
    void failingRegistryDoesNotChangeResult() {
        MeterRegistry broken = new SimpleMeterRegistry() {
            @Override
            protected Timer newTimer(Meter.Id id, DistributionStatisticConfig config, PauseDetector pauseDetector) {
                throw new IllegalStateException("지표 저장소 장애");
            }
        };
        GatewayResult result = new GatewayResult.Approved("A-1");
        when(payments.authorize(AUTHORIZE)).thenReturn(result);
        IllegalArgumentException failure = new IllegalArgumentException("호출 실패");
        when(payments.cancel(CANCEL)).thenThrow(failure);

        assertThat(metered(broken).authorize(AUTHORIZE)).isSameAs(result);
        assertThat(catchThrowable(() -> metered(broken).cancel(CANCEL))).isSameAs(failure);
    }

    @Test
    void openCircuitDoesNotReachTimer() {
        ProviderCircuits circuits =
                new ProviderCircuits(Set.of("A"), new ResilienceProperties(20, 10, 50, Duration.ofSeconds(30), 3, 20, 0));
        circuits.circuitBreaker("A").transitionToOpenState();

        GatewayResult result = new ResilientPaymentGateway(metered(registry), circuits).authorize(AUTHORIZE);

        assertThat(result).isEqualTo(new GatewayResult.NotSent(NotSentReason.CIRCUIT_OPEN));
        assertThat(MeterProbe.timerCount(registry, CALLS)).isZero();
    }
}
