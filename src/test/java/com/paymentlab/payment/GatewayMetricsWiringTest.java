package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.gateway.port.SettlementGateway;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.MeterProbe;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies.Rule;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 실제 빈에 결제사 호출 타이머와 회로 지표가 연결됐는지 확인한다(설계 5.4, 5.5). 게이트웨이는 스텁하지 않는다.
 * 레지스트리는 컨텍스트가 공유하므로 모두 실행 전후의 증가분으로 단언한다.
 */
class GatewayMetricsWiringTest extends IntegrationTest {

    private static final String RESULTS = "payment.attempt.results";
    private static final String CALLS = "payment.gateway.calls";
    private static final String TRANSITIONS = "payment.gateway.circuit.transitions";
    private static final String STATE = "payment.gateway.circuit.state";

    @Autowired
    private PaymentService paymentService;
    @Autowired
    private MeterRegistry registry;
    @Autowired
    private SettlementGateway settlementGateway;

    @BeforeEach
    void routeAThenB() {
        routePolicies.activate("test-a-then-b", List.of(Rule.of("*", "*", "A", "B")));
    }

    @AfterEach
    void restoreSharedState() {
        // 회로와 정책은 캐시된 컨텍스트가 다른 테스트와 함께 쓴다
        providerCircuits.resetAll();
        routePolicies.restoreSeed();
    }

    private PayOutcome pay() {
        testOrders.create("O-GM", Channel.ONLINE, 80_000);
        return paymentService.pay(new PayCommand(TestCallers.MEMBER, "K-GM", "O-GM", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000))), "mock-approve"));
    }

    private double count(String name, String... tags) {
        return MeterProbe.count(registry, name, tags);
    }

    private long calls(String... tags) {
        return MeterProbe.timerCount(registry, CALLS, tags);
    }

    @Test
    void settlementPortIsTimed() {
        long downloads = calls("provider", "A", "operation", "DOWNLOAD_FILE");

        settlementGateway.download("A", "transactions", LocalDate.of(2026, 12, 15), 1_000_000);

        assertThat(calls("provider", "A", "operation", "DOWNLOAD_FILE")).isEqualTo(downloads + 1);
    }

    @Test
    void permitDeniedAfterAttemptIsNotSentWithoutCall() {
        CircuitBreaker circuit = providerCircuits.circuitBreaker("A");
        circuit.transitionToOpenState();
        circuit.transitionToHalfOpenState();
        for (int i = 0; i < 3; i++) {
            assertThat(circuit.tryAcquirePermission()).isTrue();
        }
        double notSent = count(RESULTS, "provider", "A", "result", "NOT_SENT", "reason", "CIRCUIT_OPEN");
        double approvedB = count(RESULTS, "provider", "B", "result", "APPROVED");
        long callsA = calls("provider", "A");
        long callsB = calls("provider", "B", "operation", "AUTHORIZE", "outcome", "APPROVED");
        double transitions = count(TRANSITIONS);

        pay();

        assertThat(count(RESULTS, "provider", "A", "result", "NOT_SENT", "reason", "CIRCUIT_OPEN"))
                .isEqualTo(notSent + 1);
        assertThat(calls("provider", "A")).isEqualTo(callsA);
        assertThat(count(RESULTS, "provider", "B", "result", "APPROVED")).isEqualTo(approvedB + 1);
        assertThat(calls("provider", "B", "operation", "AUTHORIZE", "outcome", "APPROVED")).isEqualTo(callsB + 1);
        assertThat(count(TRANSITIONS)).isEqualTo(transitions);
    }

    @Test
    void openProviderExcludedByRouterLeavesNoTrace() {
        double opened = count(TRANSITIONS, "provider", "A", "to", "OPEN");
        providerCircuits.circuitBreaker("A").transitionToOpenState();
        // 실제 빈의 회로 지표가 연결돼 있다
        assertThat(count(TRANSITIONS, "provider", "A", "to", "OPEN")).isEqualTo(opened + 1);
        assertThat(MeterProbe.gauge(registry, STATE, "provider", "A", "state", "OPEN")).hasValue(1);
        double resultsA = count(RESULTS, "provider", "A");
        long callsA = calls("provider", "A");
        double transitionsA = count(TRANSITIONS, "provider", "A");
        double approvedB = count(RESULTS, "provider", "B", "result", "APPROVED");
        long callsB = calls("provider", "B");

        pay();

        assertThat(count(RESULTS, "provider", "A")).isEqualTo(resultsA);
        assertThat(calls("provider", "A")).isEqualTo(callsA);
        assertThat(count(TRANSITIONS, "provider", "A")).isEqualTo(transitionsA);
        assertThat(count(RESULTS, "provider", "B", "result", "APPROVED")).isEqualTo(approvedB + 1);
        assertThat(calls("provider", "B")).isEqualTo(callsB + 1);
    }

    @Test
    void realCallIsTimedOnce() {
        long calls = calls("provider", "A", "operation", "AUTHORIZE", "outcome", "APPROVED", "reason", "NONE");
        long allCalls = calls();
        double results = count(RESULTS);

        pay();

        assertThat(calls("provider", "A", "operation", "AUTHORIZE", "outcome", "APPROVED", "reason", "NONE"))
                .isEqualTo(calls + 1);
        assertThat(calls()).isEqualTo(allCalls + 1);
        assertThat(count(RESULTS)).isEqualTo(results + 1);
    }
}
