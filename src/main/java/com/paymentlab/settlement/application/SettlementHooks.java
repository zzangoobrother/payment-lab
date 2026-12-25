package com.paymentlab.settlement.application;

import java.time.LocalDate;
import org.springframework.stereotype.Component;

/**
 * 정산 작업의 동기화 지점. 운영에서는 아무것도 하지 않고, 중단·경합 테스트가 스파이로 바꿔
 * 해당 지점에서 스레드를 멈추거나 예외를 던지는 데 쓴다.
 */
@Component
public class SettlementHooks {

    /** 청구 전송 전 상태 커밋(TX-A) 직후, 외부 호출 전에 호출된다. */
    public void afterSubmitCommitted(long requestRowId) {
    }

    /** 청구 전송 응답을 받은 직후, 결과 반영 전에 호출된다. */
    public void afterSubmitResponse(long requestRowId) {
    }

    /** 적재 chunk 트랜잭션이 커밋된 직후에 호출된다. */
    public void afterChunkCommitted(long importFileId, int chunkIndex) {
    }

    /** 대사 이슈를 쓰기 직전에 호출된다. */
    public void beforeIssueWrite(long runId) {
    }

    /** 마감의 준비 트랜잭션이 커밋되기 직전에 호출된다. */
    public void beforeClosePrepareCommit(LocalDate businessDate) {
    }

    /** 마감의 청크 트랜잭션이 커밋되기 직전에 호출된다. */
    public void beforeCloseChunkCommit(long settlementRunId, int chunkIndex) {
    }

    /** 마감의 준비 트랜잭션이 커밋된 직후에 호출된다. 새로 준비했을 때만이다. */
    public void afterClosePrepared(long settlementRunId) {
    }

    /** 마감의 청크 트랜잭션이 커밋된 직후에 호출된다. */
    public void afterCloseChunkCommitted(long settlementRunId, int chunkIndex) {
    }
}
