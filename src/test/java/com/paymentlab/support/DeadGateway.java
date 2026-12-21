package com.paymentlab.support;

import java.io.IOException;
import java.net.ServerSocket;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * 연결이 성립하지 않는 테스트 전용 결제사 DEAD. 바인드한 뒤 닫은 포트를 base-url로 쓰므로 연결이 거부된다.
 * 포트는 JVM당 한 번만 정해 같은 설정을 쓰는 테스트들이 컨텍스트를 공유하게 한다.
 */
public final class DeadGateway {

    /** 테스트 전용 결제사 이름. */
    public static final String PROVIDER = "DEAD";

    /** 두 번째 테스트 전용 결제사 이름(후보 소진 시나리오용). */
    public static final String PROVIDER_2 = "DEAD2";

    private static final int CLOSED_PORT = allocateClosedPort();

    private DeadGateway() {
    }

    private static int allocateClosedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("닫힌 포트를 확보하지 못했습니다", e);
        }
    }

    /** 아무도 듣지 않는 로컬 포트. */
    public static int closedPort() {
        return CLOSED_PORT;
    }

    /** DEAD 결제사의 base-url을 닫힌 포트로 등록한다. @DynamicPropertySource에서 호출한다. */
    public static void registerProvider(DynamicPropertyRegistry registry) {
        registerProvider(registry, PROVIDER);
    }

    /** 이름을 지정한 테스트 전용 결제사를 닫힌 포트로 등록한다. */
    public static void registerProvider(DynamicPropertyRegistry registry, String provider) {
        registry.add("payment.gateway.providers." + provider + ".base-url",
                () -> "http://localhost:" + CLOSED_PORT);
    }
}
