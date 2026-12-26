package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.domain.BusinessCalendar;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.util.unit.DataSize;

/** 정산 설정의 바인딩과 기동 검증. 설정 클래스만 띄워 실제 바인딩 경로를 확인한다. */
class SettlementPropertiesTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(SettlementConfig.class);

    @Test
    void defaultsMatchDesign() {
        runner.run(context -> {
            SettlementProperties properties = context.getBean(SettlementProperties.class);
            assertThat(properties.businessZone()).isEqualTo(ZoneId.of("Asia/Seoul"));
            assertThat(properties.merchantId()).isEqualTo("M001");
            assertThat(properties.bankAccountRef()).isEqualTo("BANK-001");
            assertThat(properties.acquisitionDueDays()).isEqualTo(1);
            assertThat(properties.pendingDueDays()).isEqualTo(1);
            assertThat(properties.importFile().chunkSize()).isEqualTo(500);
            assertThat(properties.importFile().maxFileBytes()).isEqualTo(DataSize.ofMegabytes(20));
            assertThat(properties.job().lease()).isEqualTo(Duration.ofMinutes(10));
            assertThat(properties.job().asyncThreads()).isEqualTo(2);
        });
    }

    @Test
    void configuredValuesAreBound() {
        runner.withPropertyValues("settlement.business-zone=UTC", "settlement.import.chunk-size=7",
                // 전송 시간 제한은 다른 곳에서 묶는다. 모르는 하위 키로 기동이 실패하면 안 된다
                "settlement.gateway.connect-timeout=1s").run(context -> {
            assertThat(context.getBean(SettlementProperties.class).importFile().chunkSize()).isEqualTo(7);
            assertThat(context.getBean(BusinessCalendar.class).dateOf(Instant.parse("2026-12-23T15:00:00Z")))
                    .isEqualTo(LocalDate.parse("2026-12-23"));
        });
    }

    @Test
    void invalidValuesFailStartup() {
        List<String> invalid = List.of(
                "settlement.merchant-id= ",
                "settlement.merchant-id=" + "M".repeat(33),
                "settlement.acquisition-due-days=-1",
                "settlement.pending-due-days=-1",
                "settlement.import.chunk-size=0",
                "settlement.import.max-file-bytes=0",
                "settlement.job.lease=0s",
                "settlement.job.lease=-1s");

        for (String property : invalid) {
            String key = property.substring(0, property.indexOf('='));
            runner.withPropertyValues(property).run(context -> assertThat(context.getStartupFailure())
                    .as(property)
                    .rootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(key));
        }
    }

    @Test
    void bankAccountRefMustBeShortAndPlain() {
        for (String ref : new String[] {"a".repeat(33), "BANK 001", "BANK:001", "BANK%001", "계좌", ""}) {
            runner.withPropertyValues("settlement.bank-account-ref=" + ref)
                    .run(context -> assertThat(context.getStartupFailure())
                            .as(ref)
                            .rootCause()
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("settlement.bank-account-ref"));
        }
        runner.withPropertyValues("settlement.bank-account-ref=" + "aZ0_-".repeat(6) + "bk")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void providerNamesDifferingOnlyInCaseFailStartup() {
        runner.withPropertyValues("payment.gateway.providers.ab.base-url=http://localhost:1",
                "payment.gateway.providers.AB.base-url=http://localhost:2")
                .run(context -> assertThat(context.getStartupFailure())
                        .rootCause()
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("payment.gateway.providers")
                        .hasMessageContaining("AB")
                        .hasMessageContaining("ab"));
    }

    @Test
    void lowerBoundsAreAllowed() {
        runner.withPropertyValues("settlement.merchant-id=" + "M".repeat(32), "settlement.acquisition-due-days=0",
                "settlement.pending-due-days=0", "settlement.import.chunk-size=1",
                "settlement.import.max-file-bytes=1B")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void haltAfterUnresponsiveMustBePositive() {
        runner.run(context -> assertThat(context.getBean(SettlementProperties.class).submit().haltAfterUnresponsive())
                .isEqualTo(5));
        runner.withPropertyValues("settlement.submit.halt-after-unresponsive=1")
                .run(context -> assertThat(context.getBean(SettlementProperties.class).submit()
                        .haltAfterUnresponsive()).isEqualTo(1));
        for (String invalid : new String[] {"0", "-1"}) {
            runner.withPropertyValues("settlement.submit.halt-after-unresponsive=" + invalid)
                    .run(context -> assertThat(context.getStartupFailure())
                            .as(invalid)
                            .rootCause()
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("settlement.submit.halt-after-unresponsive: 1 이상이어야 합니다"));
        }
    }

    @Test
    void reconcileChunkSize() {
        runner.run(context -> assertThat(context.getBean(SettlementProperties.class).reconcile().chunkSize())
                .isEqualTo(500));
        runner.withPropertyValues("settlement.reconcile.chunk-size=7")
                .run(context -> assertThat(context.getBean(SettlementProperties.class).reconcile().chunkSize())
                        .isEqualTo(7));
        runner.withPropertyValues("settlement.reconcile.chunk-size=0")
                .run(context -> assertThat(context.getStartupFailure())
                        .rootCause()
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("settlement.reconcile.chunk-size: 1 이상이어야 합니다"));
    }

    @Test
    void asyncThreadsMustBePositive() {
        assertThat(new SettlementProperties.Job(Duration.ofMinutes(1)).asyncThreads()).isEqualTo(2);
        runner.withPropertyValues("settlement.job.async-threads=1")
                .run(context -> assertThat(context.getBean(SettlementProperties.class).job().asyncThreads())
                        .isEqualTo(1));
        for (String invalid : new String[] {"0", "-1"}) {
            runner.withPropertyValues("settlement.job.async-threads=" + invalid)
                    .run(context -> assertThat(context.getStartupFailure())
                            .as(invalid)
                            .rootCause()
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessage("settlement.job.async-threads: 1 이상이어야 합니다"));
        }
    }

    @Test
    void closeChunkSizeIsBoundAndShortConstructorUsesTheSameDefault() {
        runner.withPropertyValues("settlement.close.chunk-size=7")
                .run(context -> assertThat(context.getBean(SettlementProperties.class).close().chunkSize())
                        .isEqualTo(7));
        SettlementProperties properties = new SettlementProperties(ZoneId.of("Asia/Seoul"), "M001", "BANK-001", 1, 1,
                new SettlementProperties.Import(500, DataSize.ofMegabytes(20)),
                new SettlementProperties.Job(Duration.ofMinutes(10)));
        assertThat(properties.close().chunkSize()).isEqualTo(1);
    }

    @Test
    void closeChunkSizeDefaultsTo1AndRejectsZero() {
        runner.run(context -> assertThat(context.getBean(SettlementProperties.class).close().chunkSize())
                .isEqualTo(1));
        runner.withPropertyValues("settlement.close.chunk-size=1")
                .run(context -> assertThat(context.getBean(SettlementProperties.class).close().chunkSize())
                        .isEqualTo(1));
        runner.withPropertyValues("settlement.close.chunk-size=0")
                .run(context -> assertThat(context.getStartupFailure())
                        .rootCause()
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("settlement.close.chunk-size: 1 이상이어야 합니다"));
    }

    @Test
    void scheduleSettingsAreValidated() {
        // 기본값과 꺼진 스케줄(start-date 없음)은 통과한다
        runner.run(context -> assertThat(context.getBean(SettlementProperties.class).schedule())
                .isEqualTo(new SettlementProperties.Schedule(false, null, Duration.ofMinutes(1),
                        Duration.ofMinutes(10), Duration.ofHours(24), 7, Duration.ofMinutes(1), Duration.ofHours(1),
                        Duration.ofMinutes(10))));
        runner.withPropertyValues("settlement.schedule.enabled=true", "settlement.schedule.start-date=2026-12-16")
                .run(context -> assertThat(context.getBean(SettlementProperties.class).schedule().startDate())
                        .isEqualTo(LocalDate.of(2026, 12, 16)));
        // 경계값은 받는다
        runner.withPropertyValues("settlement.schedule.start-delay=0s", "settlement.schedule.submit-wait=24h",
                "settlement.schedule.lookback-days=1", "settlement.schedule.retry-min=1h",
                "settlement.schedule.retry-max=1h")
                .run(context -> assertThat(context).hasNotFailed());

        assertScheduleFails("settlement.schedule.start-date", "settlement.schedule.enabled=true");
        assertScheduleFails("settlement.schedule.submit-wait", "settlement.schedule.submit-wait=10m");
        assertScheduleFails("settlement.schedule.submit-wait", "settlement.schedule.submit-wait=48h",
                "settlement.schedule.lookback-days=1");
        assertScheduleFails("settlement.schedule.retry-min", "settlement.schedule.retry-min=2h");
        assertScheduleFails("settlement.schedule.lookback-days", "settlement.schedule.lookback-days=0");
        assertScheduleFails("settlement.schedule.poll-interval", "settlement.schedule.poll-interval=0s");
        assertScheduleFails("settlement.schedule.start-delay", "settlement.schedule.start-delay=-1s");
        assertScheduleFails("settlement.schedule.retry-min", "settlement.schedule.retry-min=0s");
        assertScheduleFails("settlement.schedule.retry-max", "settlement.schedule.retry-max=0s");
        assertScheduleFails("settlement.schedule.lease", "settlement.schedule.lease=0s");
    }

    private void assertScheduleFails(String key, String... properties) {
        runner.withPropertyValues(properties).run(context -> assertThat(context.getStartupFailure())
                .as(String.join(", ", properties))
                .rootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith(key + ":"));
    }
}
