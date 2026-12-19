package com.paymentlab.recovery.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.recovery.application.RecoveryProperties;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/** IntegrationTest 기본 컨텍스트(enabled=false)에는 스케줄러가 없고, 작업자와 설정은 있다. */
class RecoverySchedulerDisabledTest extends IntegrationTest {

    @Autowired
    ApplicationContext context;

    @Test
    void schedulerBeanIsAbsentWhenDisabled() {
        assertThat(context.getBeanNamesForType(RecoveryScheduler.class)).isEmpty();
        assertThat(context.getBeanNamesForType(RecoveryWorker.class)).hasSize(1);
        assertThat(context.getBeansOfType(RecoveryProperties.class)).hasSize(1);
    }
}
