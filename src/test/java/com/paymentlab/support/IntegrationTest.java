package com.paymentlab.support;

import com.paymentlab.gateway.routing.ProviderCircuits;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 모든 통합 테스트의 기반 클래스.
 * MySQL과 Mock Gateway 컨테이너는 JVM당 한 번만 띄워 공유하고, 테스트마다 데이터를 비운다.
 */
@SpringBootTest
@Import({TestOrders.class, TestRoutePolicies.class, TestClockConfig.class, TestRecoveryConfig.class,
        TestPoints.class, TestFeePolicies.class})
// 통합 테스트에서는 스케줄러가 DB를 폴링하지 않도록 끄고, 필요한 테스트가 runOnce를 직접 부른다
@TestPropertySource(properties = {"payment.recovery.enabled=false", "payment.ops.token=" + IntegrationTest.OPS_TOKEN,
        "payment.metrics.snapshot.enabled=false",
        "payment.client.online-token=" + IntegrationTest.ONLINE_TOKEN,
        "payment.client.pos-token=" + IntegrationTest.POS_TOKEN,
        "payment.order.registration-token=" + IntegrationTest.REGISTRATION_TOKEN,
        // 테스트 중 배경 갱신이 끼어들지 않게 한다. 정책을 바꾸는 테스트는 reload()를 직접 부른다
        "payment.routing.refresh-interval=1h"})
public abstract class IntegrationTest {

    /** 운영 API 테스트가 쓰는 토큰. */
    public static final String OPS_TOKEN = "test-ops-token";

    /** 결제 API 테스트가 쓰는 채널별 비밀값. */
    public static final String ONLINE_TOKEN = "test-online-token";
    public static final String POS_TOKEN = "test-pos-token";

    /** 주문 등록 API 테스트가 쓰는 주문 서비스의 비밀값. */
    public static final String REGISTRATION_TOKEN = "test-registration-token";

    private static final int MOCK_GATEWAY_PORT = 8090;

    /** 외래키 의존 순서(자식 먼저)로 비운다. */
    private static final List<String> TABLES_IN_DELETE_ORDER = List.of(
            "issue_closure", "settlement_adjustment", "settlement_item_line", "settlement_item",
            "settlement_run_target", "settlement_run",
            "reconciliation_issue", "acquisition_record", "provider_transaction_record",
            "deposit_record", "payout_record", "import_file",
            "acquisition_request", "settlement_job_run", "settlement_schedule_day",
            "point_restore_lot", "point_reservation_lot", "point_reservation", "point_ledger", "point_lot", "point_account",
            "ops_audit_log", "recovery_task", "payment_entry", "idempotency_request",
            "outbox_event", "payment_cancel_item", "payment_cancel", "payment_attempt", "payment_leg",
            "payment_quote_line", "payment_quote", "order_item", "orders", "payment");

    private static final Network NETWORK = Network.newNetwork();

    @ServiceConnection
    protected static final MySQLContainer MYSQL = new MySQLContainer("mysql:9.7")
            .withNetwork(NETWORK)
            .withNetworkAliases("mysql")
            // 설정이 다른 테스트마다 Spring 컨텍스트(연결 풀)가 캐시로 남아 기본 151개를 넘기므로 올린다
            .withCommand("--max-connections=600");

    static final GenericContainer<?> MOCK_GATEWAY;
    static final GenericContainer<?> MOCK_GATEWAY_B;

    static {
        // 수동으로 한 번만 시작하고 JVM 종료 시 Ryuk이 정리한다.
        MYSQL.start();

        Path mockDir = Path.of(System.getProperty("mockpg.dir"));
        MOCK_GATEWAY = newMockGateway(mockDir, "A", "mockpg");
        MOCK_GATEWAY_B = newMockGateway(mockDir, "B", "mockpg_b");
        MOCK_GATEWAY.start();
        MOCK_GATEWAY_B.start();
    }

    /** 같은 이미지·네트워크·관리 플래그로 결제사별 Mock 컨테이너를 만든다. DB만 결제사마다 다르다. */
    private static GenericContainer<?> newMockGateway(Path mockDir, String providerId, String database) {
        return new GenericContainer<>(new ImageFromDockerfile()
                .withFileFromPath("Dockerfile", mockDir.resolve("Dockerfile"))
                .withFileFromPath("build/libs/mock-gateway.jar", mockDir.resolve("build/libs/mock-gateway.jar")))
                .withNetwork(NETWORK)
                .withExposedPorts(MOCK_GATEWAY_PORT)
                .withEnv("MOCKPG_PROVIDER_ID", providerId)
                .withEnv("MOCKPG_DB_URL", "jdbc:mysql://mysql:3306/" + database + "?createDatabaseIfNotExist=true")
                .withEnv("MOCKPG_DB_USERNAME", "root")
                .withEnv("MOCKPG_DB_PASSWORD", MYSQL.getPassword())
                .withEnv("MOCKPG_ADMIN_CLOCK_CONTROL_ENABLED", "true")
                .withEnv("MOCKPG_ADMIN_RESET_ENABLED", "true")
                .withEnv("MOCKPG_ADMIN_FAULT_INJECTION_ENABLED", "true")
                // 설계 유효 기한. 테스트마다 앱·Mock 시계를 TestTime으로 동기화한다
                .withEnv("MOCKPG_AUTHORIZATION_WINDOW", "5m")
                .waitingFor(Wait.forHttp("/admin/stats").forStatusCode(200));
    }

    /** Spring 컨텍스트 없이 같은 MySQL을 쓰는 테스트(Mock 재시작)가 공유 컨테이너를 얻는 통로. */
    public static MySQLContainer sharedMysql() {
        return MYSQL;
    }

    /** 공유 MySQL이 속한 Docker 네트워크. 전용 Mock 컨테이너가 "mysql" 별칭으로 접속하게 한다. */
    public static Network sharedNetwork() {
        return NETWORK;
    }

    /**
     * 공유 MySQL의 다른 데이터베이스(예: Mock의 mockpg)에 root로 직접 연결한다. 호출자가 닫는다.
     * root 비밀번호가 {@code MYSQL.getPassword()}와 같다는 컨테이너 설정에 기대고 있다.
     */
    public static Connection mockDbConnection(String database) throws SQLException {
        String url = MYSQL.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/" + database + "$1");
        return DriverManager.getConnection(url, "root", MYSQL.getPassword());
    }

    /** 결과 집합을 컬럼 라벨 순서를 유지하는 행 목록으로 읽는다(Mock DB 검증용). */
    public static List<Map<String, Object>> readRows(ResultSet rs) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        int columns = rs.getMetaData().getColumnCount();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int c = 1; c <= columns; c++) {
                row.put(rs.getMetaData().getColumnLabel(c), rs.getObject(c));
            }
            rows.add(row);
        }
        return rows;
    }

    @DynamicPropertySource
    static void gatewayProperties(DynamicPropertyRegistry registry) {
        registry.add("payment.gateway.providers.A.base-url", IntegrationTest::mockGatewayBaseUrl);
        registry.add("payment.gateway.providers.B.base-url", IntegrationTest::mockGatewayBBaseUrl);
    }

    static String mockGatewayBaseUrl() {
        return "http://" + MOCK_GATEWAY.getHost() + ":" + MOCK_GATEWAY.getMappedPort(MOCK_GATEWAY_PORT);
    }

    static String mockGatewayBBaseUrl() {
        return "http://" + MOCK_GATEWAY_B.getHost() + ":" + MOCK_GATEWAY_B.getMappedPort(MOCK_GATEWAY_PORT);
    }

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected TestOrders testOrders;

    @Autowired
    protected TestRoutePolicies routePolicies;

    @Autowired
    protected TestTime testTime;

    @Autowired
    protected TestPoints testPoints;

    @Autowired
    protected TestFeePolicies feePolicies;

    @Autowired
    protected MockGatewayClient mockGateway;

    @Autowired
    @Qualifier("mockGatewayB")
    protected MockGatewayClient mockGatewayB;

    @Autowired
    protected ProviderCircuits providerCircuits;

    @BeforeEach
    void cleanUp() {
        // 앞선 테스트가 연 회로가 다음 테스트로 새지 않게 한다
        providerCircuits.resetAll();
        // 앞선 테스트가 시드 복원에 실패했어도 시드 정책으로 시작한다
        routePolicies.restoreSeed();
        feePolicies.restoreSeed();
        for (String table : TABLES_IN_DELETE_ORDER) {
            jdbcTemplate.execute("DELETE FROM " + table);
        }
        // 주기 상태는 행이 하나뿐이라 지우지 않고 처음 값으로 되돌린다
        jdbcTemplate.update("UPDATE settlement_schedule_state SET lease_owner = NULL, lease_until = NULL,"
                + " resume_settlement_run_id = NULL, resume_attempts = 0, resume_next_at = NULL");
        mockGateway.reset();
        mockGatewayB.reset();
        // Mock reset은 시계를 건드리지 않으므로 매 테스트 시작 시 두 시계를 같은 기준 시각으로 맞춘다
        testTime.set(TestTime.BASE_TIME);
    }
}
