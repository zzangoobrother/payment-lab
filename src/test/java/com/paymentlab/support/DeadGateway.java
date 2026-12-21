package com.paymentlab.support;

import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * 연결이 성립하지 않는 테스트 전용 결제사 DEAD. 특권 포트(9)를 base-url로 쓴다.
 * 비루트 프로세스는 이 포트를 바인드할 수 없어 연결 거부가 안정적이다(임의 포트는 다른 프로세스가 잡을 수 있다).
 * DEAD와 DEAD2는 같은 주소를 가리키며, 둘 다 연결이 거부된다.
 */
public final class DeadGateway {

    /** 테스트 전용 결제사 이름. */
    public static final String PROVIDER = "DEAD";

    /** 두 번째 테스트 전용 결제사 이름(후보 소진 시나리오용). */
    public static final String PROVIDER_2 = "DEAD2";

    private static final int REFUSED_PORT = 9;

    private DeadGateway() {
    }

    /** 아무도 듣지 않는 특권 로컬 포트. */
    public static int closedPort() {
        return REFUSED_PORT;
    }

    /** DEAD 결제사의 base-url을 연결 거부 포트로 등록한다. @DynamicPropertySource에서 호출한다. */
    public static void registerProvider(DynamicPropertyRegistry registry) {
        registerProvider(registry, PROVIDER);
    }

    /** 이름을 지정한 테스트 전용 결제사를 연결 거부 포트로 등록한다. */
    public static void registerProvider(DynamicPropertyRegistry registry, String provider) {
        registry.add("payment.gateway.providers." + provider + ".base-url",
                () -> "http://localhost:" + REFUSED_PORT);
    }
}
