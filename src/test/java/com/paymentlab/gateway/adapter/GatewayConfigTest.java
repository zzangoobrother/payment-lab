package com.paymentlab.gateway.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class GatewayConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(GatewayConfig.class)
            .withBean(SimpleMeterRegistry.class);

    @Test
    void connectFailureAsNotSentDefaultsToTrueAndCanBeDisabled() {
        runner.withPropertyValues("payment.gateway.providers.A.base-url=http://localhost:9999").run(context ->
                assertThat(context.getBean(GatewayProperties.class).connectFailureAsNotSent()).isTrue());
        runner.withPropertyValues("payment.gateway.providers.A.base-url=http://localhost:9999",
                "payment.gateway.connect-failure-as-not-sent=false").run(context ->
                assertThat(context.getBean(GatewayProperties.class).connectFailureAsNotSent()).isFalse());
    }

    private static final String URL_A = "payment.gateway.providers.A.base-url=http://localhost:9999";

    private static String stackTrace(Throwable t) {
        java.io.StringWriter w = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(w));
        return w.toString();
    }

    private void assertFailsWith(ApplicationContextRunner r, String... fragments) {
        r.run(context -> {
            assertThat(context).hasFailed();
            for (String fragment : fragments) {
                // 바인더가 속성 경로를 소문자로 보고하는 경우가 있어 대소문자를 무시한다
                assertThat(org.springframework.util.StringUtils.hasText(fragment)).isTrue();
                assertThat(stackTrace(context.getStartupFailure()).toLowerCase())
                        .contains(fragment.toLowerCase());
            }
        });
    }

    @Test
    void defaultsApplyWhenOmitted() {
        runner.withPropertyValues(URL_A).run(context -> {
            assertThat(context).hasNotFailed();
            GatewayProperties properties = context.getBean(GatewayProperties.class);
            GatewayProperties.Provider provider = properties.providers().get("A");
            assertThat(provider.connectTimeout()).isEqualTo(java.time.Duration.ofMillis(300));
            assertThat(provider.readTimeout()).isEqualTo(java.time.Duration.ofSeconds(2));
        });
    }

    @Test
    void sixteenCharProviderNameStarts() {
        String name = "P".repeat(16);
        runner.withPropertyValues("payment.gateway.providers." + name + ".base-url=https://pg.example.com")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void seventeenCharProviderNameFails() {
        String name = "P".repeat(17);
        assertFailsWith(runner.withPropertyValues(URL_A,
                "payment.gateway.providers." + name + ".base-url=https://pg.example.com"),
                "payment.gateway.providers", "16");
    }

    @Test
    void blankProviderNameFails() {
        assertFailsWith(runner.withPropertyValues("payment.gateway.providers.\" \".base-url=http://localhost:9999",
                URL_A), "payment.gateway.providers");
    }

    @Test
    void missingBaseUrlFails() {
        assertFailsWith(runner.withPropertyValues("payment.gateway.providers.A.connect-timeout=1s"),
                "payment.gateway.providers.A.base-url");
    }

    @Test
    void invalidBaseUrlsFail() {
        for (String bad : new String[] {"/relative/path", "ftp://localhost:21", "http://", "https:///path",
                "localhost:8091", "file:///tmp/x"}) {
            assertFailsWith(runner.withPropertyValues("payment.gateway.providers.A.base-url=" + bad),
                    "payment.gateway.providers.A.base-url");
        }
    }

    @Test
    void nonPositiveTimeoutsFail() {
        for (String bad : new String[] {"0", "0s", "-1s", "-5ms"}) {
            assertFailsWith(runner.withPropertyValues(URL_A,
                    "payment.gateway.providers.A.connect-timeout=" + bad),
                    "payment.gateway.providers.A.connect-timeout");
            assertFailsWith(runner.withPropertyValues(URL_A,
                    "payment.gateway.providers.A.read-timeout=" + bad),
                    "payment.gateway.providers.A.read-timeout");
        }
    }

    @Test
    void providerNamedPointIsRejected() {
        for (String name : new String[] {"POINT", "point", "Point"}) {
            assertFailsWith(runner.withPropertyValues(URL_A,
                    "payment.gateway.providers." + name + ".base-url=https://pg.example.com"),
                    "payment.gateway.providers");
            GatewayProperties.Provider provider = new GatewayProperties.Provider(
                    java.net.URI.create("https://pg.example.com"), null, null);
            assertThatThrownBy(() -> new GatewayProperties(java.util.Map.of(name, provider), true))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("payment.gateway.providers: 예약된 결제사 이름입니다");
        }
    }

    @Test
    void providerNameRejectsColonAndReservedWord() {
        // TestPropertyValues가 "키=값"을 나눌 때 첫 ':' 또는 첫 '=' 중 앞의 것을 구분자로 써서
        // 키가 "...providers[A"에서 잘린다. 그래서 키에 콜론이 든 경우는 설정 객체를 직접 만들어 확인한다
        GatewayProperties.Provider provider = new GatewayProperties.Provider(
                java.net.URI.create("https://pg.example.com"), null, null);
        assertThatThrownBy(() -> new GatewayProperties(java.util.Map.of("A", provider, "A:B", provider), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("payment.gateway.providers");
        assertFailsWith(runner.withPropertyValues(URL_A,
                "payment.gateway.providers.cancel.base-url=https://pg.example.com"),
                "payment.gateway.providers");
        assertFailsWith(runner.withPropertyValues(URL_A,
                "payment.gateway.providers.CANCEL.base-url=https://pg.example.com"),
                "payment.gateway.providers");
        runner.withPropertyValues(URL_A).run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void allMethodRetryWithConnectFailureAsNotSentRefusesStartup() {
        String key = "jdk.httpclient.enableAllMethodRetry";
        String old = System.getProperty(key);
        try {
            System.setProperty(key, "true");
            assertThatThrownBy(() -> GatewayConfig.requireNoAllMethodRetry(true))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("jdk.httpclient.enableAllMethodRetry")
                    .hasMessageContaining("payment.gateway.connect-failure-as-not-sent");
            // 분류를 끈 배포(false)는 승인 쪽 검사는 막지 않는다
            GatewayConfig.requireNoAllMethodRetry(false);
            System.clearProperty(key);
            GatewayConfig.requireNoAllMethodRetry(true);
        } finally {
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
    }

    @Test
    void allMethodRetryRefusesSettlementClientRegardlessOfConnectFailureSetting() {
        String key = "jdk.httpclient.enableAllMethodRetry";
        String old = System.getProperty(key);
        try {
            System.setProperty(key, "true");
            assertThatThrownBy(GatewayConfig::requireNoAllMethodRetryForSettlement)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("jdk.httpclient.enableAllMethodRetry");
            // 승인 쪽 검사를 통과하는 설정이어도 정산 클라이언트 때문에 기동하지 않는다
            assertFailsWith(runner.withPropertyValues(URL_A,
                    "payment.gateway.connect-failure-as-not-sent=false"), "settlementGateway", key);
            System.clearProperty(key);
            GatewayConfig.requireNoAllMethodRetryForSettlement();
        } finally {
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
    }

    @Test
    void allMethodRetryValueInterpretationMirrorsJdk() {
        String key = "jdk.httpclient.enableAllMethodRetry";
        String old = System.getProperty(key);
        try {
            // 빈 값(-D만 준 경우)과 대소문자 무관한 true는 켜진 것으로 본다
            for (String on : new String[] {"", "TRUE", "true"}) {
                System.setProperty(key, on);
                assertThatThrownBy(() -> GatewayConfig.requireNoAllMethodRetry(true))
                        .as("값 '%s'", on)
                        .isInstanceOf(IllegalStateException.class);
                GatewayConfig.requireNoAllMethodRetry(false);
            }
            System.setProperty(key, "false");
            GatewayConfig.requireNoAllMethodRetry(true);
        } finally {
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
    }
}
