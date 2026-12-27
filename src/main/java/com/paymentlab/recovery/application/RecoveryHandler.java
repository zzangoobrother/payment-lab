package com.paymentlab.recovery.application;

import com.paymentlab.recovery.domain.ApplyFailure;
import java.util.Optional;

/**
 * 작업 유형별 처리기. 조회는 트랜잭션 밖에서, 반영은 처리기가 여는 자기 트랜잭션(READ_COMMITTED)에서 수행한다.
 */
public interface RecoveryHandler<R> {

    /** 이 처리기가 맡는 작업 유형. */
    String taskType();

    /** 외부 조회(보상 취소 작업은 검증 뒤 전송). 트랜잭션 밖에서 호출된다. */
    R inquire(ClaimedTask claimed);

    /** 그 결과가 결제사의 상태에 대해 알려 주는 것. */
    ProviderSignal signal(R result);

    /**
     * 조회 결과 반영. 자기 트랜잭션(READ_COMMITTED)을 연다.
     * 불변식 위반으로 결과를 버렸으면 그 사유를 돌려준다(롤백이 아니므로 호출자가 반영 트랜잭션이 끝난 뒤 기록한다).
     * 정상 경합으로 버렸거나 반영했으면 빈 값이다. 반영 트랜잭션이 롤백되면 예외가 그대로 전파된다.
     */
    Optional<ApplyFailure> apply(ClaimedTask claimed, R result);
}
