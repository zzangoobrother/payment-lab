package com.paymentlab.payment.application;

import java.time.Instant;

/**
 * 결제 흐름(TX1·TX2)이 복구 작업을 만들고 바꾸는 창구. payment가 recovery를 직접 의존하지 않도록
 * 인터페이스는 payment에 두고 구현은 recovery.application이 맡는다.
 * 모든 메서드는 호출자의 트랜잭션 안에서 실행되며, 작업 행은 락 순서의 마지막에 잠근다.
 */
public interface RecoveryScheduling {

    /** 승인 조회 작업 유형. 값은 recovery 쪽 {@code RecoveryTask.INQUIRE_AUTHORIZATION}과 같아야 한다(단위 테스트로 고정). */
    String INQUIRE_AUTHORIZATION = "INQUIRE_AUTHORIZATION";

    /** 취소 조회 작업 유형. 값은 recovery 쪽 {@code RecoveryTask.INQUIRE_CANCELLATION}과 같아야 한다(단위 테스트로 고정). */
    String INQUIRE_CANCELLATION = "INQUIRE_CANCELLATION";

    /** 보상 취소 전송 작업 유형. 값은 recovery 쪽 {@code RecoveryTask.SEND_COMPENSATION_CANCEL}과 같아야 한다(단위 테스트로 고정). */
    String SEND_COMPENSATION_CANCEL = "SEND_COMPENSATION_CANCEL";

    /** 작업을 PENDING으로 만든다. taskType은 위의 {@code INQUIRE_*} 또는 {@code SEND_COMPENSATION_CANCEL} 상수다. */
    void scheduleInquiry(long attemptId, String taskType, Instant nextRunAt, Instant now);

    /**
     * TX2: 작업 행을 잠그고 상태를 돌려준다. 호출자는 도메인 변경 전에 불러 DONE이면 아무것도 바꾸지 않고 돌아가야 한다.
     * 작업이 없으면 IllegalStateException이다.
     */
    InquiryTaskState lockInquiry(long attemptId, String taskType);

    /**
     * TX2': 작업 행을 잠그고 상태와 lease 만료 시각을 함께 돌려준다. {@link #lockInquiry}는 작업자가 선점해도 PENDING이라
     * 선점 여부를 알 수 없어, 우회처럼 선점 중인 작업을 건드리면 안 되는 호출자가 쓴다. 작업이 없으면 IllegalStateException이다.
     */
    InquiryTaskLease lockInquiryLease(long attemptId, String taskType);

    /** TX2: 결과가 확정되어 더 조회할 필요가 없으므로 작업을 DONE으로 닫는다. */
    void completeInquiry(long attemptId, String taskType, Instant now);

    /** TX2 Unknown: 작업의 다음 실행 시각을 Attempt의 next_check_at과 같게 맞추고 lease를 해제한다. */
    void scheduleInquiryAfterUnknown(long attemptId, String taskType, Instant nextRunAt, Instant now);
}
