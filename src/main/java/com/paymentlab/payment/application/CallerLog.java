package com.paymentlab.payment.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 호출자에 관한 로그. 비밀값과 형식을 제한하지 않은 외부 입력(orderRef, 멱등 키)은 받지 않는다.
 */
final class CallerLog {

    private static final Logger log = LoggerFactory.getLogger(CallerLog.class);

    private CallerLog() {
    }

    /**
     * 대상이 있는데 호출자의 것이 아니거나, 호출자가 다루지 않는 채널을 요청해 거부했다.
     * 응답은 없는 거래와 같으므로 운영자는 이 로그로 구분한다. 대상을 조회하지 않았으면 targetId는 null이다.
     */
    static void denied(String operation, Caller caller, Long targetId) {
        log.warn("소유권 거부: operation={}, caller={}, targetId={}", operation, caller.logLabel(), targetId);
    }

    /**
     * POS 단말의 결제 생성·취소. 멱등 범위가 단말을 구분하지 않아 누가 했는지 찾을 곳이 이 로그뿐이다.
     * 단말이 아니면 남기지 않는다.
     */
    static void posRequest(String operation, long paymentId, Caller caller, boolean started) {
        if (caller instanceof Caller.Terminal terminal) {
            log.info("POS 요청: operation={}, paymentId={}, terminalId={}, started={}", operation, paymentId,
                    terminal.terminalId(), started);
        }
    }
}
