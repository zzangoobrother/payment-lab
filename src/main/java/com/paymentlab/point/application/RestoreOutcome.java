package com.paymentlab.point.application;

/** 포인트 복원의 결과. 두 값 모두 포인트가 실제로 반환돼 있음을 뜻한다. */
public enum RestoreOutcome {
    /** 이번 호출에서 복원했다. */
    RESTORED,
    /** 이미 복원한 취소 건이며 RESTORE 원장과 나눈 결과로 근거를 확인했다. 아무것도 바꾸지 않았다. */
    ALREADY_RESTORED
}
