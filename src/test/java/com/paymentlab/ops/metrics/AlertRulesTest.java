package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.fail;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.output.ToStringConsumer;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.utility.MountableFile;

/**
 * 저장소의 {@code monitoring/prometheus}를 그대로 복사해 promtool로 검사한다(설계 5.10, M-17).
 * 앱은 띄우지 않는다.
 */
class AlertRulesTest {

    private static final String IMAGE = "prom/prometheus:v3.13.1";
    private static final String DIR = "/monitoring";

    @Test
    void configAndRulesPassPromtool() {
        promtool("check", "config", DIR + "/prometheus.yml");
        promtool("check", "rules", DIR + "/rules/payment-lab.rules.yml");
        promtool("test", "rules", DIR + "/tests/payment-lab.test.yml");
    }

    /** 한 번 실행하고 끝나는 컨테이너다. 종료 코드가 0이 아니면 출력과 함께 실패한다. */
    private static void promtool(String... args) {
        ToStringConsumer output = new ToStringConsumer();
        try (GenericContainer<?> container = new GenericContainer<>(IMAGE)
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of("monitoring/prometheus")), DIR)
                .withCreateContainerCmdModifier(command -> command.withEntrypoint("promtool"))
                .withCommand(args)
                .withLogConsumer(output)
                .withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(1)))) {
            try {
                container.start();
            } catch (RuntimeException e) {
                fail("promtool " + String.join(" ", args) + " 실패\n" + output.toUtf8String(), e);
            }
        }
    }
}
