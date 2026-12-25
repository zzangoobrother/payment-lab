package com.paymentlab.settlement.domain;

/** 일별 체인 영업일 행의 상태(4d 설계 5.2). DONE과 EXPIRED는 다시 바뀌지 않는다. */
public enum ScheduleDayStatus {
    /** 할 일이 남았거나 남았을 수 있다 */
    OPEN,
    /** 영업일이 끝났다 */
    DONE,
    /** 끝나지 않은 채 따라잡기 상한을 넘겼다 */
    EXPIRED
}
