package com.paymentlab.payment.application;

import org.hibernate.exception.ConstraintViolationException;
import java.util.NoSuchElementException;
import java.util.function.Supplier;

/** TX1 진입의 멱등 키 충돌 처리. 결제 생성과 취소가 같은 규칙을 쓴다. */
final class IdempotentPrepare {

    static final String IDEMPOTENCY_CONSTRAINT = "uk_idempotency_scope_operation_key";

    private IdempotentPrepare() {
    }

    /**
     * TX1을 실행하고, 멱등 키 유일 제약 충돌이면 롤백된 TX1과 별개의 새 트랜잭션에서 먼저 처리된 요청을 조회한다.
     * 조회 대상이 없으면(NoSuchElementException) 원래 예외를 다시 던진다.
     */
    static <T> T run(Supplier<T> prepare, Supplier<T> findExisting) {
        try {
            return prepare.get();
        } catch (RuntimeException e) {
            if (!isIdempotencyConflict(e)) {
                throw e;
            }
            try {
                return findExisting.get();
            } catch (NoSuchElementException missing) {
                throw e;
            }
        }
    }

    /** 원인 체인에서 Hibernate 제약 위반을 찾아 멱등 키 유일 제약일 때만 true. */
    static boolean isIdempotencyConflict(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException violation) {
                String name = violation.getConstraintName();
                return name != null
                        && (name.equals(IDEMPOTENCY_CONSTRAINT) || name.endsWith("." + IDEMPOTENCY_CONSTRAINT));
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
