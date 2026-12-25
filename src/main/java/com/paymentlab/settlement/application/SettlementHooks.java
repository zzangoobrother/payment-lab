package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.JobType;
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

    /** 일별 체인의 주기가 미완료 회차를 읽은 직후에 호출된다. */
    public void afterPreparedRunRead(long settlementRunId) {
    }

    /** 일별 체인의 주기가 단계의 작업을 부르기 직전에 호출된다. 대사와 마감의 scope는 "*"다. */
    public void beforeChainStep(LocalDate businessDate, String scope, JobType type) {
    }

    /** 일별 체인의 주기가 영업일의 판정(DayPlanner.plan)을 읽기 직전에 호출된다. */
    public void beforeChainDayPlan(LocalDate businessDate) {
    }
}
