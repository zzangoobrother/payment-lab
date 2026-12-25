package com.paymentlab.payment.application;

import org.springframework.stereotype.Component;

/**
 * 결제 TX1의 동기화 지점. 운영에서는 아무것도 하지 않고, 동시성 테스트가 스파이로 바꿔
 * "소유권을 확인한 직후 주문 잠금 전"에 다른 트랜잭션을 끼워 넣는 데 쓴다.
 */
@Component
public class PayHooks {

    /** 주문의 소유권을 확인한 직후, 주문 행 잠금 전에 호출된다. */
    public void afterOwnershipCheck(long orderId) {
    }
}
