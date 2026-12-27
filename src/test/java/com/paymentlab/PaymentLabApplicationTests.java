package com.paymentlab;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

// 시드 라우팅 정책이 A·B를 쓰므로 둘 다 설정한다(기동 시 정책 검증)
@SpringBootTest(properties = {
        "payment.gateway.providers.A.base-url=http://localhost:9",
        "payment.gateway.providers.B.base-url=http://localhost:9"})
@Testcontainers
// 캐시에 남으면 이 컨텍스트의 recovery- 스레드가 RecoverySchedulerTest의 스레드 이름 단언에 섞이므로 끝나면 닫는다
@DirtiesContext
class PaymentLabApplicationTests {

    // 실제 운영 대상과 동일한 MySQL 9.7 컨테이너를 사용한다.
    @Container
    @ServiceConnection
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:9.7");

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void 정책_갱신과_복구_작업자가_스케줄러_스레드를_나눠_쓰지_않는다() {
        // 복구 루프는 공용 스케줄러가 아니라 결제사마다의 전용 스레드에서 돈다
        assertThat(Thread.getAllStackTraces().keySet()).extracting(Thread::getName)
                .contains("recovery-A", "recovery-B");
    }

    @Test
    void 컨텍스트가_로드되고_V1_마이그레이션이_적용된다() {
        // Flyway가 V1을 성공적으로 적용했는지 이력 테이블로 검증한다.
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '1' AND success = 1",
                Integer.class);
        assertThat(count).isEqualTo(1);
    }
}
