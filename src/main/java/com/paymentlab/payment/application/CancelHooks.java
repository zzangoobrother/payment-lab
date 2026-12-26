package com.paymentlab.payment.application;

import org.springframework.stereotype.Component;

/**
 * 취소 TX1의 동기화 지점. 운영에서는 아무것도 하지 않고, 동시성 테스트가 스파이로 바꿔
 * "소유자를 읽은 직후 잠금 전"에서 스레드를 멈추는 데 쓴다.
 */
@Component
public class CancelHooks {

    /** {@code findOwnerById}로 소유권을 확인한 직후, Payment 잠금 전에 호출된다. */
    public void afterOwnerRead(long paymentId) {
    }

    /**
     * 멱등 행이 없음을 확인한 직후, Payment 잠금 전에 호출된다(테스트 동기화 지점).
     * 같은 키의 다른 요청이 그 사이 끝나는 경합을 재현하는 데 쓴다.
     */
    public void afterIdempotencyMiss(long paymentId) {
    }

    /** TX1이 커밋돼 {@code prepare}가 반환된 직후, 응답을 만들기 전에 호출된다. */
    public void afterPrepare(long paymentId) {
    }
}
