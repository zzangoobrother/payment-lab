package com.paymentlab.settlement.application;

/**
 * 결제사가 연속으로 응답하지 않아 남은 청구를 보내지 않고 멈췄다(4d 설계 5.5).
 * 그때까지 보낸 청구의 결과와 건수는 이미 커밋돼 있다.
 */
public class AcquisitionSubmitHaltedException extends RuntimeException {

    public AcquisitionSubmitHaltedException(String provider, int consecutive) {
        super("결제사가 응답하지 않아 매입 청구를 멈췄습니다: provider=" + provider + ", consecutive=" + consecutive);
    }
}
