package com.paymentlab.gateway.adapter;

/**
 * 승인 호출 전에 스레드가 인터럽트돼 Bulkhead 허가를 얻지 못했다. 결제사 포화가 아니므로 우회하지 않고 호출자에게 전파한다.
 * 인터럽트 플래그는 그대로 남겨 둔다.
 */
public class ProviderCallInterruptedException extends RuntimeException {

    public ProviderCallInterruptedException() {
        super("승인 호출 전에 스레드가 인터럽트되었습니다");
    }
}
