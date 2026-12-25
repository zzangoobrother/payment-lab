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
    void closeChunkSizeDefaultsTo20AndRejectsZero() {
        runner.run(context -> assertThat(context.getBean(SettlementProperties.class).close().chunkSize())
                .isEqualTo(20));
        runner.withPropertyValues("settlement.close.chunk-size=1")
                .run(context -> assertThat(context.getBean(SettlementProperties.class).close().chunkSize())
                        .isEqualTo(1));
        runner.withPropertyValues("settlement.close.chunk-size=0")
                .run(context -> assertThat(context.getStartupFailure())
                        .rootCause()
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("settlement.close.chunk-size: 1 이상이어야 합니다"));
    }
}
