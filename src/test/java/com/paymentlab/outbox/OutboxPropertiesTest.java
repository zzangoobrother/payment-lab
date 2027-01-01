package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.paymentlab.outbox.adapter.OrderEventClient;
import com.paymentlab.outbox.application.OutboxSender;
import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.outbox.worker.OutboxConfig;
import com.paymentlab.outbox.worker.OutboxDeliveryCheck;
import com.paymentlab.outbox.worker.OutboxScheduler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;

/** 전송 설정의 기동 검사와 빈 등록(Phase 6c 설계 5.6, O-16). */
@ExtendWith(OutputCaptureExtension.class)
class OutboxPropertiesTest {

    @Configuration
    @EnableConfigurationProperties(OutboxProperties.class)
    static class PropertiesOnly {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesOnly.class);

    private final ApplicationContextRunner workers = runner.withUserConfiguration(OutboxConfig.class)
            .withBean(OutboxStore.class, () -> mock(OutboxStore.class))
            .withBean(OrderEventClient.class, () -> mock(OrderEventClient.class))
            .withBean(Clock.class, Clock::systemUTC)
            .withBean(SimpleMeterRegistry.class);

    private static final String URL = "payment.outbox.order-service-url=http://localhost:8070";
    private static final String TOKEN = "payment.outbox.order-service-token=secret-token";

    @Test
    void defaults() {
        runner.run(context -> {
            OutboxProperties properties = context.getBean(OutboxProperties.class);
            assertThat(properties.senders()).isEqualTo(4);
            assertThat(properties.batchSize()).isEqualTo(10);
            assertThat(properties.pollInterval()).isEqualTo(Duration.ofMillis(500));
            assertThat(properties.lease()).isEqualTo(Duration.ofSeconds(30));
            assertThat(properties.pauseOnFailure()).isEqualTo(Duration.ofSeconds(5));
            assertThat(properties.senderEnabled()).isTrue();
        });
    }

    @ParameterizedTest
    @CsvSource({"senders, 0", "senders, 9", "batch-size, 0", "batch-size, 11", "lease, 23s", "connect-timeout, 0ms",
            "read-timeout, 0ms", "poll-interval, 0ms", "pause-on-failure, 0ms"})
    void outOfRangeFailsStartup(String name, String value) {
        runner.withPropertyValues("payment.outbox." + name + "=" + value).run(context -> assertThat(context)
                .hasFailed().getFailure().hasStackTraceContaining("payment.outbox." + name));
    }

    @ParameterizedTest
    @CsvSource({"senders, 1", "senders, 8", "batch-size, 1", "lease, 23001ms"})
    void boundariesStart(String name, String value) {
        runner.withPropertyValues("payment.outbox." + name + "=" + value)
                .run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost:8070", "ftp://secret-host", "http://", "/", "http://bad host",
            "//secret-host", "secret-host", "http://user:secret-host@localhost:8070",
            "http://localhost:8070?key=secret-host", "http://localhost:8070/#secret-host"})
    void invalidUrlFailsStartupWithoutTheValue(String url) {
        runner.withPropertyValues("payment.outbox.order-service-url=" + url, TOKEN).run(context -> {
            assertThat(context).hasFailed();
            StringBuilder messages = new StringBuilder();
            for (Throwable t = context.getStartupFailure(); t != null; t = t.getCause()) {
                messages.append(t.getMessage()).append('\n');
            }
            assertThat(messages.toString()).contains("payment.outbox.order-service-url은 사용자 정보와 쿼리가 없는 http 또는 https")
                    .doesNotContain("secret-host", "localhost:8070", "secret-token");
        });
    }

    @Test
    void httpsUrlStarts() {
        runner.withPropertyValues("payment.outbox.order-service-url=https://order.example:443/", TOKEN)
                .run(context -> assertThat(context.getBean(OutboxProperties.class).orderServiceUrl())
                        .isEqualTo("https://order.example:443"));
    }

    @Test
    void environmentVariablesReachTheProperties() {
        runner.withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("PAYMENT_ORDER_SERVICE_URL=http://order.example:8070",
                        "ORDER_PAYMENT_EVENT_TOKEN=from-environment")
                .run(context -> {
                    OutboxProperties properties = context.getBean(OutboxProperties.class);
                    assertThat(properties.orderServiceUrl()).isEqualTo("http://order.example:8070");
                    assertThat(properties.orderServiceToken()).isEqualTo("from-environment");
                });
    }

    @Test
    void noBeansWithoutUrl() {
        workers.run(context -> assertThat(context).doesNotHaveBean(OutboxSender.class)
                .doesNotHaveBean(OutboxScheduler.class));
        workers.withPropertyValues("payment.outbox.order-service-url= ", TOKEN)
                .run(context -> assertThat(context).doesNotHaveBean(OutboxSender.class)
                        .doesNotHaveBean(OutboxScheduler.class));
    }

    @Test
    void urlRegistersSenderAndScheduler() {
        workers.withPropertyValues(URL, TOKEN).run(context -> assertThat(context).hasSingleBean(OutboxSender.class)
                .hasSingleBean(OutboxScheduler.class));
    }

    /** 배경 전송은 컨텍스트가 뜰 때가 아니라 앱이 준비됐을 때 스스로 시작하고, 컨텍스트가 닫히면 멈춘다. */
    @Test
    void schedulerStartsWhenApplicationIsReady() {
        AtomicReference<OutboxScheduler> started = new AtomicReference<>();
        workers.withPropertyValues(URL, TOKEN).run(context -> {
            OutboxScheduler scheduler = context.getBean(OutboxScheduler.class);
            started.set(scheduler);
            assertThat(scheduler.isRunning()).isFalse();

            context.publishEvent(new ApplicationReadyEvent(new SpringApplication(), new String[0],
                    context.getSourceApplicationContext(), Duration.ZERO));

            assertThat(scheduler.isRunning()).isTrue();
        });
        assertThat(started.get().isRunning()).isFalse();
    }

    /** 등록은 받는데 보낼 곳이 없으면 적체 지표도 알림도 없으므로 기동 때 알린다. */
    @ParameterizedTest
    @CsvSource({"registration-secret, '', true", "registration-secret, http://localhost:8070, false",
            "'', '', false"})
    void warnsWhenOrdersAreRegisteredButNotDelivered(String registrationToken, String url, boolean warned,
            CapturedOutput output) {
        runner.withUserConfiguration(OutboxDeliveryCheck.class)
                .withPropertyValues("payment.order.registration-token=" + registrationToken,
                        "payment.outbox.order-service-url=" + url, TOKEN)
                .run(context -> assertThat(context).hasNotFailed());

        assertThat(output.getOut().contains("결제 이벤트를 보내지 않습니다")).isEqualTo(warned);
        assertThat(output.getAll()).doesNotContain("registration-secret");
    }

    @Test
    void senderCanBeDisabled() {
        workers.withPropertyValues(URL, TOKEN, "payment.outbox.sender-enabled=false")
                .run(context -> assertThat(context).hasSingleBean(OutboxSender.class)
                        .doesNotHaveBean(OutboxScheduler.class));
    }
}
