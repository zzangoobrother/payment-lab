package com.paymentlab.support;

import java.nio.file.Path;
import java.time.Duration;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * 실제 주문 서비스 컨테이너(Phase 6c 설계 6의 O-17). 공유 MySQL의 {@code order_lab}을 쓰고, 테스트 JVM에서
 * 도는 결제 앱을 {@code host.testcontainers.internal}로 부른다. 이 컨테이너가 필요한 테스트만 만든다.
 */
public final class OrderServiceContainer extends GenericContainer<OrderServiceContainer> {

    public static final String DATABASE = "order_lab";
    /** 주문 API를 부르는 앞단의 비밀값. */
    public static final String CLIENT_TOKEN = "test-order-client-token";
    /** 결제가 이벤트를 보낼 때의 비밀값. */
    public static final String EVENT_TOKEN = "test-payment-event-token";

    private static final int PORT = 8070;

    /**
     * @param paymentPort 호스트에서 이미 듣고 있는 결제 앱의 포트. 컨테이너를 만들기 전에 열어 두어야 한다
     */
    public static OrderServiceContainer create(int paymentPort) {
        Testcontainers.exposeHostPorts(paymentPort);
        return new OrderServiceContainer(Path.of(System.getProperty("orderservice.dir")), paymentPort);
    }

    private OrderServiceContainer(Path moduleDir, int paymentPort) {
        super(new ImageFromDockerfile()
                .withFileFromPath("Dockerfile", moduleDir.resolve("Dockerfile"))
                .withFileFromPath("build/libs/order-service.jar",
                        moduleDir.resolve("build/libs/order-service.jar")));
        withNetwork(IntegrationTest.sharedNetwork());
        withExposedPorts(PORT);
        withEnv("ORDER_DB_URL", "jdbc:mysql://mysql:3306/" + DATABASE + "?createDatabaseIfNotExist=true");
        withEnv("ORDER_DB_USERNAME", "root");
        withEnv("ORDER_DB_PASSWORD", IntegrationTest.sharedMysql().getPassword());
        withEnv("ORDER_CLIENT_TOKEN", CLIENT_TOKEN);
        withEnv("ORDER_PAYMENT_EVENT_TOKEN", EVENT_TOKEN);
        withEnv("PAYMENT_ORDER_REGISTRATION_TOKEN", IntegrationTest.REGISTRATION_TOKEN);
        withEnv("PAYMENT_BASE_URL", "http://host.testcontainers.internal:" + paymentPort);
        // 인증 헤더 없는 조회가 401이면 웹 서버와 인터셉터까지 뜬 것이다
        waitingFor(Wait.forHttp("/v1/orders/ONLINE/ready").forStatusCode(401)
                .withStartupTimeout(Duration.ofMinutes(2)));
    }

    public String url() {
        return "http://" + getHost() + ":" + getMappedPort(PORT);
    }
}
