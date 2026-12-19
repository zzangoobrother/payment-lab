package com.paymentlab.payment.application;

import org.springframework.stereotype.Component;

/**
 * 취소 TX1의 동기화 지점. 운영에서는 아무것도 하지 않고, 동시성 테스트가 스파이로 바꿔
 * "채널을 읽은 직후 잠금 전"에서 스레드를 멈추는 데 쓴다.
 */
@Component
public class CancelHooks {

    /** {@code findChannelById} 직후, Payment 잠금 전에 호출된다. */
    public void afterChannelRead(long paymentId) {
    }

    /** TX1이 커밋돼 {@code prepare}가 반환된 직후, 응답을 만들기 전에 호출된다. */
    public void afterPrepare(long paymentId) {
    }
}
