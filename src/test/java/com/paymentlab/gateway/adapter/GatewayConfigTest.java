package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class GatewayConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(GatewayConfig.class);

    @Test
    void startupFailsWhenDefaultProviderHasNoEntry() {
        runner.withPropertyValues("payment.gateway.default-provider=A").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("default-provider");
        });
    }

    @Test
    void startsWhenDefaultProviderIsConfigured() {
        runner.withPropertyValues("payment.gateway.default-provider=A",
                "payment.gateway.providers.A.base-url=http://localhost:9999")
                .run(context -> assertThat(context).hasNotFailed());
    }
}
