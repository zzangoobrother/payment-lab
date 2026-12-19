package com.paymentlab.recovery.application;

/**
 * 작업 유형별 처리기. 조회는 트랜잭션 밖에서, 반영은 처리기가 여는 자기 트랜잭션(READ_COMMITTED)에서 수행한다.
 */
public interface RecoveryHandler<R> {

    /** 이 처리기가 맡는 작업 유형. */
    String taskType();

    /** 외부 조회. 트랜잭션 밖에서 호출된다. */
    R inquire(ClaimedTask claimed);

    /** 조회 결과 반영. 자기 트랜잭션(READ_COMMITTED)을 연다. */
    void apply(ClaimedTask claimed, R result);
}
