package com.paymentlab.support;

import com.paymentlab.point.application.EarnCommand;
import com.paymentlab.point.application.PointEarnService;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.transaction.support.TransactionTemplate;

/** 테스트용 포인트 적립 도우미. 운영 적립 서비스를 트랜잭션으로 감싸 부른다(감사 로그 없음). */
@TestComponent
public class TestPoints {

    private final PointEarnService earnService;
    private final TransactionTemplate transactions;
    private final TestTime testTime;

    @Autowired
    public TestPoints(PointEarnService earnService, TransactionTemplate transactions, TestTime testTime) {
        this.earnService = earnService;
        this.transactions = transactions;
        this.testTime = testTime;
    }

    /** 적립하고 만든 Lot의 ID를 돌려준다. */
    public long earn(long memberId, long amount, Instant expiresAt) {
        EarnCommand command = new EarnCommand(memberId, Money.won(amount), expiresAt, "test-" + UUID.randomUUID());
        return transactions.execute(status -> earnService.earn(command, testTime.now()).lotId());
    }
}
