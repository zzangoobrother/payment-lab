package com.mockpg;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Mock Gateway 테스트의 공용 기반 클래스.
 * MySQL 컨테이너는 JVM당 한 번만 띄우고 JVM 종료 시 Ryuk이 정리한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class MockDatabaseTest {

    private static final MySQLContainer MYSQL = new MySQLContainer("mysql:9.7");

    static {
        MYSQL.start();
    }

    /** performance_schema 조회처럼 앱 계정에 없는 권한이 필요한 테스트용 관리자 연결. */
    static java.sql.Connection adminConnection() throws java.sql.SQLException {
        return java.sql.DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }
}
