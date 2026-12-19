package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** 처리기 등록 검증. Spring 컨텍스트 없이 생성자를 직접 호출한다. */
class RecoveryWorkerRegistrationTest {

    @Test
    void duplicateHandlerTaskTypeFailsFast() {
        RecoveryHandler<Object> first = stubHandler("INQUIRE_AUTHORIZATION");
        RecoveryHandler<Object> second = stubHandler("INQUIRE_AUTHORIZATION");

        // 생성자는 선점기·설정을 쓰지 않으므로 null을 넘겨도 등록 단계에서 바로 실패해야 한다
        assertThatThrownBy(() -> new RecoveryWorker(null, List.of(first, second), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("INQUIRE_AUTHORIZATION");
    }

    private static RecoveryHandler<Object> stubHandler(String taskType) {
        return new RecoveryHandler<>() {
            @Override
            public String taskType() {
                return taskType;
            }

            @Override
            public Object inquire(ClaimedTask claimed) {
                return null;
            }

            @Override
            public void apply(ClaimedTask claimed, Object result) {
            }
        };
    }
}
