package com.paymentlab.support;

import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.mysql.MySQLContainer;

/** InnoDB 잠금 대기가 실제로 생길 때까지 기다린다. 고정 sleep이 아니라 상태 폴링이다(상한 5초). */
public final class LockWaits {

    private LockWaits() {
    }

    /** table의 잠금을 기다리는 요청이 expected건 이상이 될 때까지 기다린다. */
    public static void await(String table, int expected) {
        MySQLContainer mysql = IntegrationTest.sharedMysql();
        // performance_schema 조회에는 권한이 필요하므로 root 계정으로 별도 연결한다
        JdbcTemplate root = new JdbcTemplate(
                new DriverManagerDataSource(mysql.getJdbcUrl(), "root", mysql.getPassword()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (root.queryForObject("""
                SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                WHERE l.OBJECT_SCHEMA = ? AND l.OBJECT_NAME = ?""", Long.class,
                mysql.getDatabaseName(), table) < expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("5초 안에 관측되지 않았다: " + table + " 잠금 대기 " + expected + "건");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("폴링 중 인터럽트되었다", e);
            }
        }
    }
}
