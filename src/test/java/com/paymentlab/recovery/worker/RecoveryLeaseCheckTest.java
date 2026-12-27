package com.paymentlab.recovery.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.gateway.adapter.GatewayProperties;
import com.paymentlab.recovery.application.RecoveryProperties;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class RecoveryLeaseCheckTest {

    private static GatewayProperties.Provider provider(long connectMillis, long readMillis) {
        return new GatewayProperties.Provider(URI.create("http://localhost:1"), Duration.ofMillis(connectMillis),
                Duration.ofMillis(readMillis));
    }

    private static RecoveryLeaseCheck check(Duration lease, Map<String, GatewayProperties.Provider> providers) {
        RecoveryProperties recovery = new RecoveryProperties(true, Duration.ofSeconds(1), 10, lease,
                Duration.ofMinutes(30), 3, Duration.ofSeconds(30));
        return new RecoveryLeaseCheck(recovery, new GatewayProperties(providers, true));
    }

    @Test
    void defaultConfigurationDoesNotWarn(CapturedOutput output) {
        RecoveryLeaseCheck check = check(Duration.ofSeconds(30), Map.of("A", provider(300, 2_000)));

        check.logIfLeaseTooShort();

        assertThat(output.getAll()).doesNotContain("task-lease");
    }

    @Test
    void leaseEqualToMaxInquiryTimeWarns(CapturedOutput output) {
        RecoveryLeaseCheck check = check(Duration.ofMillis(2_300), Map.of("A", provider(300, 2_000)));

        check.logIfLeaseTooShort();

        assertThat(output.getAll()).contains("task-lease").contains("provider=A");
    }

    @Test
    void leaseOneMillisAboveMaxDoesNotWarn(CapturedOutput output) {
        check(Duration.ofMillis(2_301), Map.of("A", provider(300, 2_000))).logIfLeaseTooShort();

        assertThat(output.getAll()).doesNotContain("task-lease");
    }

    @Test
    void onlyProviderExceedingLeaseIsNamed(CapturedOutput output) {
        RecoveryLeaseCheck check = check(Duration.ofSeconds(5),
                Map.of("A", provider(300, 2_000), "B", provider(2_000, 5_000)));

        check.logIfLeaseTooShort();

        assertThat(output.getAll()).contains("provider=B").doesNotContain("provider=A");
    }
}
