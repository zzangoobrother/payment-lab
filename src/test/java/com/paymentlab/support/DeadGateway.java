package com.paymentlab.support;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * 연결이 성립하지 않는 테스트 전용 결제사 DEAD. 특권 포트(9)를 base-url로 쓴다.
 * 비루트 프로세스는 이 포트를 바인드할 수 없어 연결 거부가 안정적이지만 리스너가 없다는 보장은 아니므로,
 * 등록 전에 각 주소에서 실제로 연결이 거부되는지 한 번 확인하고 아니면 원인이 드러나게 실패한다.
 * DEAD와 DEAD2는 같은 주소를 가리키며, 둘 다 연결이 거부된다.
 * <p>
 * 테스트가 소유한 "바인드만 하고 listen하지 않는 소켓"으로 포트를 예약하는 방식은 쓰지 않는다.
 * macOS에서는 그런 소켓에 연결하면 거부되지 않고 연결 시간 초과가 나므로(IPv4 루프백 기준 확인) 이 테스트의 전제가 깨진다.
 */
public final class DeadGateway {

    /** 테스트 전용 결제사 이름. */
    public static final String PROVIDER = "DEAD";

    /** 두 번째 테스트 전용 결제사 이름(후보 소진 시나리오용). */
    public static final String PROVIDER_2 = "DEAD2";

    private static final int REFUSED_PORT = 9;
    private static final int PRECHECK_TIMEOUT_MILLIS = 1000;

    private static boolean refusalVerified;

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
        verifyRefusedOnce();
        registry.add("payment.gateway.providers." + provider + ".base-url",
                () -> "http://localhost:" + REFUSED_PORT);
    }

    /** localhost의 모든 주소에서 연결이 거부되는지 JVM당 한 번 확인한다. */
    private static synchronized void verifyRefusedOnce() {
        if (!refusalVerified) {
            verifyRefused(REFUSED_PORT);
            refusalVerified = true;
        }
    }

    /** 각 주소에 연결해 ConnectException(거부)만 통과시킨다. 연결되거나 다른 실패면 IllegalStateException. */
    static void verifyRefused(int port) {
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName("localhost");
        } catch (IOException e) {
            throw new IllegalStateException("localhost 주소를 확인할 수 없습니다", e);
        }
        for (InetAddress address : addresses) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, port), PRECHECK_TIMEOUT_MILLIS);
                throw new IllegalStateException("DEAD 결제사 주소 " + address + ":" + port
                        + "에서 연결이 받아들여졌습니다. 다른 프로세스가 포트를 쓰고 있어 연결 거부를 가정하는 테스트가 틀어집니다");
            } catch (ConnectException refused) {
                // 기대한 결과
            } catch (IOException e) {
                throw new IllegalStateException("DEAD 결제사 주소 " + address + ":" + port
                        + "의 연결이 거부가 아닌 방식으로 실패했습니다(" + e.getClass().getSimpleName()
                        + "). 연결 거부를 가정하는 테스트가 틀어집니다", e);
            }
        }
    }
}
