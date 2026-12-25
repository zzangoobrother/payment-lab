package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/** 결제 API 비밀값 설정의 바인딩과 기동 검증. */
class ClientPropertiesTest {

    @Configuration
    @EnableConfigurationProperties(ClientProperties.class)
    static class Config {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(Config.class);

    @Test
    void startsWithoutTokens() {
        runner.run(context -> {
            ClientProperties properties = context.getBean(ClientProperties.class);
            assertThat(properties.onlineToken()).isEmpty();
            assertThat(properties.posToken()).isEmpty();
        });
    }

    @Test
    void startsWithOnlyOneToken() {
        runner.withPropertyValues("payment.client.online-token=online-secret")
                .run(context -> assertThat(context.getBean(ClientProperties.class).onlineToken())
                        .isEqualTo("online-secret"));
        runner.withPropertyValues("payment.client.pos-token=pos-secret")
                .run(context -> assertThat(context.getBean(ClientProperties.class).posToken())
                        .isEqualTo("pos-secret"));
    }

    @Test
    void sameTokensFailStartup() {
        runner.withPropertyValues("payment.client.online-token=same", "payment.client.pos-token=same")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void toStringHidesTokens() {
        assertThat(new ClientProperties("online-secret", "pos-secret").toString())
                .doesNotContain("online-secret", "pos-secret");
    }
}
