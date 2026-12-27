package com.paymentlab.gateway.adapter;

import jakarta.annotation.PostConstruct;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 기동 시점에 기존 거래가 참조하는 결제사가 설정에 남아 있는지 점검한다.
 * 라우팅 정책에서 결제사를 빼는 것과 결제사 클라이언트 설정을 지우는 것은 다르다.
 * <ul>
 * <li>미확정 시도(SENDING, UNKNOWN. 승인·취소 모두)나 대기 중인(PENDING) 복구 작업이 가리키는 시도의 결제사가 설정에
 * 없으면 조회할 곳도 그 작업을 맡을 곳도 없으므로 기동을 거부한다. 이름은 바이트로 비교한다.</li>
 * <li>취소 가능한 PAID 결제의 승인 원장 결제사가 설정에 없으면 기동은 허용하고 결제사 이름과 건수만 WARN으로 남긴다.
 * 완료된 모든 과거 거래에 설정을 영구히 강제하지 않기 위해서다. 해당 결제의 취소는 다른 결제사로 대체하지 않고 503으로 거절된다.</li>
 * </ul>
 * 예외·로그에는 결제사 이름과 건수만 담고 설정값(URL 등)은 담지 않는다.
 */
@Component
public class ProviderReferenceGuard {

    private static final Logger log = LoggerFactory.getLogger(ProviderReferenceGuard.class);

    private final JdbcTemplate jdbcTemplate;
    private final GatewayProperties properties;

    public ProviderReferenceGuard(JdbcTemplate jdbcTemplate, GatewayProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
    }

    @PostConstruct
    void checkOnStartup() {
        verifyUnresolvedAttempts();
        Map<String, Long> paid = unconfiguredPaidProviders();
        if (!paid.isEmpty()) {
            log.warn("설정에 없는 결제사의 승인 원장을 가진 PAID 결제가 있습니다. 해당 결제의 취소는 503으로 거절됩니다: providers={}", paid);
        }
    }

    /** 미확정 시도나 대기 중인 복구 작업의 결제사가 설정에 없으면 결제사 이름만 담아 예외를 던진다. */
    public void verifyUnresolvedAttempts() {
        Map<String, Long> missing = new TreeMap<>();
        // 컬럼 정렬로 묶으면 대소문자만 다른 이름이 설정에 있는 이름에 합쳐져 놓친다
        jdbcTemplate.query("""
                SELECT r.provider AS provider, COUNT(*) AS cnt
                FROM (SELECT id, provider COLLATE utf8mb4_0900_bin AS provider FROM payment_attempt
                      WHERE status IN ('SENDING', 'UNKNOWN')
                      UNION
                      SELECT a.id, a.provider COLLATE utf8mb4_0900_bin FROM recovery_task t
                      JOIN payment_attempt a ON a.id = t.attempt_id
                      WHERE t.state = 'PENDING') r
                GROUP BY r.provider""",
                rs -> {
                    String provider = rs.getString("provider");
                    if (!properties.providers().containsKey(provider)) {
                        missing.put(provider, rs.getLong("cnt"));
                    }
                });
        if (!missing.isEmpty()) {
            throw new IllegalStateException("미확정 시도나 대기 중인 복구 작업이 참조하는 결제사가 설정에 없습니다: " + missing.keySet());
        }
    }

    /** 승인 원장의 결제사가 설정에 없는 PAID 결제의 결제사별 건수. */
    public Map<String, Long> unconfiguredPaidProviders() {
        Map<String, Long> result = new TreeMap<>();
        jdbcTemplate.query("""
                SELECT a.provider AS provider, COUNT(DISTINCT p.id) AS cnt
                FROM payment p
                JOIN payment_leg l ON l.payment_id = p.id
                JOIN payment_entry e ON e.leg_id = l.id AND e.action = 'AUTHORIZE'
                JOIN payment_attempt a ON a.id = e.attempt_id
                WHERE p.status = 'PAID'
                GROUP BY a.provider""",
                rs -> {
                    String provider = rs.getString("provider");
                    if (!properties.providers().containsKey(provider)) {
                        result.put(provider, rs.getLong("cnt"));
                    }
                });
        return result;
    }
}
