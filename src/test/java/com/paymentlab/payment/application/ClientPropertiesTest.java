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
        String secret = "shared-secret-7f3a9c2e";
        runner.withPropertyValues("payment.client.online-token=" + secret, "payment.client.pos-token=" + secret)
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable failure = context.getStartupFailure();
                    assertThat(failure).rootCause()
                            .isExactlyInstanceOf(IllegalArgumentException.class)
                            .hasMessage("payment.client.online-token과 payment.client.pos-token은 서로 달라야 합니다");
                    // 감싼 예외의 메시지에도 비밀값이 없어야 한다
                    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                        assertThat(String.valueOf(cause.getMessage())).doesNotContain(secret);
                    }
                });
    }

    @Test
    void toStringHidesTokens() {
        assertThat(new ClientProperties("online-secret", "pos-secret").toString())
                .doesNotContain("online-secret", "pos-secret");
    }
}
