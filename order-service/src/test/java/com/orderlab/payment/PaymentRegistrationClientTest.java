package com.orderlab.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PaymentRegistrationClientTest {

    /** 주소에 계정 정보가 섞여 있어도 기동 실패 메시지에 설정값이 남지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"http://user:s3cret@bad host", "http://s3cret.example/{x}", "ftp://s3cret.example",
            "s3cret.example:8080", "http://user:s3cret@localhost:8080", "http://localhost:8080?key=s3cret"})
    void failsStartupWithoutEchoingBaseUrl(String baseUrl) {
        new ApplicationContextRunner()
                .withBean(PaymentRegistrationClient.class)
                .withPropertyValues("payment.base-url=" + baseUrl, "payment.order-registration-token=t")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("payment.base-url");
                    StringWriter trace = new StringWriter();
                    context.getStartupFailure().printStackTrace(new PrintWriter(trace));
                    assertThat(trace.toString()).doesNotContain("s3cret");
                });
    }
}
