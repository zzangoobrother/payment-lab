package com.paymentlab.shared.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.idempotency.IdempotencyRequest;
import com.paymentlab.shared.idempotency.IdempotencyRequestRepository;
import com.paymentlab.support.IntegrationTest;
import java.time.Instant;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 실제 MySQL의 중복 키 오류에서 Hibernate가 제약 이름을 어떻게 뽑는지, 그리고 요약이 값을 새기지 않는지 확인한다. */
class SqlFailureSummaryMysqlTest extends IntegrationTest {

    @Autowired
    IdempotencyRequestRepository repository;

    @Test
    void duplicateValueCannotInjectConstraintNameIntoSummary() {
        // 중복된 값 안에 "' for key '" 구간을 넣어 MySQL 메시지 파서를 속일 수 있는지 본다
        String key = "x' for key 'SENTINEL-CN";
        repository.saveAndFlush(IdempotencyRequest.of("ONLINE", "CREATE_PAYMENT", key, "h".repeat(64), 1L, Instant.now()));

        assertThatThrownBy(() -> repository.saveAndFlush(
                IdempotencyRequest.of("ONLINE", "CREATE_PAYMENT", key, "h".repeat(64), 2L, Instant.now())))
                .satisfies(error -> {
                    ConstraintViolationException violation = findViolation(error);
                    // 재현 결과를 남긴다: Hibernate가 돌려준 이름과 요약 결과
                    System.out.println("[M-2 재현] getConstraintName=" + violation.getConstraintName());
                    String summary = SqlFailureSummary.of(error);
                    System.out.println("[M-2 재현] summary=" + summary);
                    assertThat(summary).doesNotContain("SENTINEL-CN").doesNotContain(key);
                });
    }

    private static ConstraintViolationException findViolation(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException v) {
                return v;
            }
        }
        throw new AssertionError("ConstraintViolationException이 없습니다", error);
    }
}
