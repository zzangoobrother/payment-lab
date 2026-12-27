package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.net.URI;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * 설정에서 빠진 결제사를 참조하는 기존 거래를 기동 시점에 어떻게 다루는지 검증한다.
 * 점검 메서드를 시드한 행에 직접 호출하며 별도 Spring 컨텍스트를 만들지 않는다.
 */
class ProviderReferenceGuardTest extends RecoveryScenarios {

    @org.springframework.beans.factory.annotation.Autowired
    com.paymentlab.payment.application.CancelPreparation cancelPreparation;

    private static final GatewayProperties.Provider ANY = new GatewayProperties.Provider(
            URI.create("http://localhost:1"), null, null);

    private ProviderReferenceGuard guardConfiguring(String... providers) {
        Map<String, GatewayProperties.Provider> configured = new java.util.HashMap<>();
        for (String provider : providers) {
            configured.put(provider, ANY);
        }
        return new ProviderReferenceGuard(jdbcTemplate, new GatewayProperties(configured, true));
    }

    private void moveAttemptsTo(long paymentId, String provider) {
        jdbcTemplate.update("""
                UPDATE payment_attempt SET provider = ? WHERE leg_id IN
                (SELECT id FROM payment_leg WHERE payment_id = ?)""", provider, paymentId);
    }

    /**
     * DB는 컨텍스트들이 함께 쓰고, 새 컨텍스트는 다음 테스트의 정리보다 먼저 뜬다.
     * 옮긴 결제사를 남기면 그 기동 점검이 실패하므로 되돌린다.
     */
    @AfterEach
    void restoreProviders() {
        jdbcTemplate.update("UPDATE payment_attempt SET provider = 'A'"
                + " WHERE provider COLLATE utf8mb4_0900_bin NOT IN ('A', 'B')");
    }

    @Test
    void startupFailsWhenSendingAttemptProviderIsNotConfigured() {
        Sending sending = prepareSending("O-PG1", "mock-approve");
        moveAttemptsTo(sending.paymentId(), "GONE");

        assertThatThrownBy(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GONE")
                .hasMessageNotContaining("http");
    }

    @Test
    void startupFailsWhenUnknownAttemptProviderIsNotConfigured() {
        long paymentId = paymentService.pay(command("K-PG2", testOrderRef("O-PG2"), AMOUNT, "mock-delay-3000"))
                .view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("UNKNOWN");
        moveAttemptsTo(paymentId, "GONE2");

        assertThatThrownBy(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GONE2");
    }

    @Test
    void startupFailsWhenUnresolvedCancelAttemptProviderIsNotConfigured() {
        long paymentId = paidPayment("O-PG3");
        // 취소를 접수만 하고(SENDING) 전송 전에 멈춘 상태를 만든다
        cancelPreparation.prepare(new com.paymentlab.payment.application.CancelCommand(TestCallers.MEMBER,
                "c-pg3", paymentId));
        jdbcTemplate.update("""
                UPDATE payment_attempt SET provider = 'GONE3' WHERE operation = 'CANCEL' AND leg_id IN
                (SELECT id FROM payment_leg WHERE payment_id = ?)""", paymentId);

        assertThatThrownBy(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GONE3");
    }

    @Test
    void startupPassesWhenAllUnresolvedProvidersConfigured() {
        prepareSending("O-PG4", "mock-approve");

        assertThatCode(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts()).doesNotThrowAnyException();
    }

    @Test
    void resolvedAttemptsOfDroppedProviderDoNotBlockStartup() {
        long paymentId = paidPayment("O-PG5");
        moveAttemptsTo(paymentId, "GONE");

        // 확정된 거래(SUCCEEDED)는 기동을 막지 않는다
        assertThatCode(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts()).doesNotThrowAnyException();
    }

    @Test
    void paidPaymentsOfUnconfiguredProviderAreCountedNotRejected() {
        long first = paidPayment("O-PG6");
        long second = paidPayment("O-PG7");
        paidPayment("O-PG8");
        moveAttemptsTo(first, "GONE");
        moveAttemptsTo(second, "GONE");

        assertThat(guardConfiguring("A", "B").unconfiguredPaidProviders()).containsExactly(Map.entry("GONE", 2L));
        assertThatCode(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts()).doesNotThrowAnyException();
    }

    private void makeTaskPending(long paymentId) {
        jdbcTemplate.update("""
                UPDATE recovery_task SET state = 'PENDING' WHERE attempt_id IN
                (SELECT a.id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                 WHERE l.payment_id = ?)""", paymentId);
    }

    @Test
    void startupFailsWhenPendingTaskProviderIsNotConfigured() {
        long paymentId = paidPayment("O-PG9");
        makeTaskPending(paymentId);
        moveAttemptsTo(paymentId, "GONE");

        assertThatThrownBy(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GONE");
    }

    @Test
    void startupFailsWhenProviderDiffersOnlyInCase() {
        // 설정에 있는 'A'와 같은 묶음이 되면 놓친다
        prepareSending("O-PG10", "mock-approve");
        Sending lower = prepareSending("O-PG11", "mock-approve");
        moveAttemptsTo(lower.paymentId(), "a");

        assertThatThrownBy(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[a]");
    }

    @Test
    void parkedAndDoneTasksDoNotBlockStartup() {
        long done = paidPayment("O-PG12");
        long parked = paidPayment("O-PG13");
        jdbcTemplate.update("""
                UPDATE recovery_task SET state = 'PARKED', parked_at = NOW(6) WHERE attempt_id IN
                (SELECT a.id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                 WHERE l.payment_id = ?)""", parked);
        moveAttemptsTo(done, "GONE");
        moveAttemptsTo(parked, "GONE");
        assertThat(count("SELECT COUNT(*) FROM recovery_task WHERE state = 'DONE'")).isEqualTo(1);

        assertThatCode(() -> guardConfiguring("A", "B").verifyUnresolvedAttempts()).doesNotThrowAnyException();
    }

    private String testOrderRef(String ref) {
        testOrders.create(ref, com.paymentlab.shared.Channel.ONLINE, AMOUNT);
        return ref;
    }
}
