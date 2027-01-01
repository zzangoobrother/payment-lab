package com.paymentlab.ops.metrics;

import java.time.Instant;

/** 함께 갱신하는 지표 묶음 하나(설계 5.7). 묶음마다 따로 실행하고 실패를 따로 잡는다. */
public interface SnapshotGroup {

    /** 갱신 주기. FAST는 {@code interval}, SLOW는 {@code settlement-interval}이다. */
    enum Cadence { FAST, SLOW }

    /** 마지막 성공 시각의 {@code group} 태그 값: recovery, db_lock, settlement, point, outbox. */
    String name();

    Cadence cadence();

    /** 실패하면 예외를 던진다. 모든 쿼리가 끝난 뒤에 게이지를 바꿔, 실패해도 마지막 값이 남게 한다. */
    void refresh(Instant now);
}
