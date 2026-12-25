package com.paymentlab.support;

import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.gateway.port.AcquisitionSubmission;
import com.paymentlab.gateway.port.AcquisitionSubmitResult;
import com.paymentlab.gateway.port.SettlementGateway;
import java.util.function.Predicate;
import org.mockito.Mockito;

/**
 * 매입 청구 전송의 장애를 {@link SettlementGateway} 스파이로 만든다. Mock 결제사는 "접수하지 않는다",
 * "접수하고도 응답을 계속 잃는다"를 만들 수 없어 여기서 만든다.
 * 고른 청구에만 걸리므로 겹치지 않는 조건을 여러 번 걸 수 있고, 나머지는 실제로 보낸다.
 */
public final class TestGatewayFaults {

    private static final String COMMUNICATION_ERROR = "COMMUNICATION_ERROR";
    private static final String INVALID_RESPONSE = "INVALID_RESPONSE";

    private TestGatewayFaults() {
    }

    /** 결제사에 닿지 않는다. 전송하지 않고 무응답을 돌려준다. */
    public static void neverReaches(SettlementGateway spy, Predicate<AcquisitionSubmission> which) {
        doAnswer(invocation -> new AcquisitionSubmitResult.Unknown(COMMUNICATION_ERROR, true))
                .when(spy).submit(matching(which));
    }

    /** 결제사는 받았지만 응답을 잃는다. */
    public static void losesResponseAfterAccepting(SettlementGateway spy, Predicate<AcquisitionSubmission> which) {
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new AcquisitionSubmitResult.Unknown(COMMUNICATION_ERROR, true);
        }).when(spy).submit(matching(which));
    }

    /** 응답은 오지만 해석할 수 없다. */
    public static void garbles(SettlementGateway spy, Predicate<AcquisitionSubmission> which) {
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new AcquisitionSubmitResult.Unknown(INVALID_RESPONSE, false);
        }).when(spy).submit(matching(which));
    }

    /** 걸어 둔 장애를 모두 푼다. 호출 기록도 지워진다. */
    public static void heal(SettlementGateway spy) {
        Mockito.reset(spy);
    }

    // 다음 장애를 걸 때 앞서 건 조건이 null로 평가되므로 null은 맞지 않는 것으로 둔다
    private static AcquisitionSubmission matching(Predicate<AcquisitionSubmission> which) {
        return argThat(submission -> submission != null && which.test(submission));
    }
}
