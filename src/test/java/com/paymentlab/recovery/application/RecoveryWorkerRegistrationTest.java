package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.recovery.domain.ApplyFailure;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 처리기 등록 검증. Spring 컨텍스트 없이 생성자를 직접 호출한다. */
class RecoveryWorkerRegistrationTest {

    @Test
    void duplicateHandlerTaskTypeFailsFast() {
        RecoveryHandler<Object> first = stubHandler("INQUIRE_AUTHORIZATION");
        RecoveryHandler<Object> second = stubHandler("INQUIRE_AUTHORIZATION");

        // 생성자는 선점기·설정을 쓰지 않으므로 null을 넘겨도 등록 단계에서 바로 실패해야 한다
        assertThatThrownBy(() -> new RecoveryWorker(null, List.of(first, second), null, null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("INQUIRE_AUTHORIZATION");
    }

    /** 처리기 세 개의 작업 유형이 서로 달라 함께 등록된다. 생성자는 협력 객체를 쓰지 않는다. */
    @Test
    void threeHandlerTypesRegisterTogether() {
        List<RecoveryHandler<?>> handlers = List.of(new AuthorizationInquiryHandler(null, null),
                new CancellationInquiryHandler(null, null), new CompensationCancelHandler(null, null, null));

        assertThat(handlers).extracting(RecoveryHandler::taskType).containsExactlyInAnyOrder(
                "INQUIRE_AUTHORIZATION", "INQUIRE_CANCELLATION", "SEND_COMPENSATION_CANCEL");
        assertThatCode(() -> new RecoveryWorker(null, handlers, null, null, null, null)).doesNotThrowAnyException();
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
            public ProviderSignal signal(Object result) {
                return ProviderSignal.ANSWERED;
            }

            @Override
            public Optional<ApplyFailure> apply(ClaimedTask claimed, Object result) {
                return Optional.empty();
            }
        };
    }
}
