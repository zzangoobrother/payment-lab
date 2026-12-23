package com.paymentlab.shared.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.infrastructure.PaymentRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.idempotency.IdempotencyRequest;
import com.paymentlab.shared.idempotency.IdempotencyRequestRepository;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import java.time.Instant;
import java.util.List;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 실제 MySQL의 중복 키 오류에서 Hibernate가 제약 이름을 어떻게 뽑는지, 그리고 요약이 값을 새기지 않는지 확인한다. */
class SqlFailureSummaryMysqlTest extends IntegrationTest {

    @Autowired
    IdempotencyRequestRepository repository;
    @Autowired
    PaymentRepository paymentRepository;

    @Test
    void duplicateValueCannotInjectConstraintNameIntoSummary() {
        // 중복된 값 안에 "' for key '" 구간을 넣어 MySQL 메시지 파서를 속일 수 있는지 본다
        String key = "x' for key 'SENTINEL-CN";
        // payment_id FK를 만족하도록 실제 결제를 만든다. 유일 제약 위반만 일어나야 한다
        long paymentId = paymentRepository.save(Payment.start("O-SQL", Channel.ONLINE, 1L, Money.won(1_000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(1_000))), "GENERAL", Instant.now())).id();
        repository.saveAndFlush(
                IdempotencyRequest.of("ONLINE", "CREATE_PAYMENT", key, "h".repeat(64), paymentId, Instant.now()));

        assertThatThrownBy(() -> repository.saveAndFlush(
                IdempotencyRequest.of("ONLINE", "CREATE_PAYMENT", key, "h".repeat(64), paymentId, Instant.now())))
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
