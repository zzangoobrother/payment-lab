package com.paymentlab.support;

import com.paymentlab.point.domain.PointAccount;
import com.paymentlab.point.domain.PointLedgerEntry;
import com.paymentlab.point.domain.PointLot;
import com.paymentlab.point.infrastructure.PointAccountRepository;
import com.paymentlab.point.infrastructure.PointLedgerRepository;
import com.paymentlab.point.infrastructure.PointLotRepository;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.transaction.support.TransactionTemplate;

/** 테스트용 포인트 적립 도우미. 계정·Lot·원장을 한 트랜잭션에서 만든다. */
@TestComponent
public class TestPoints {

    private final PointAccountRepository accounts;
    private final PointLotRepository lots;
    private final PointLedgerRepository ledger;
    private final TransactionTemplate transactions;
    private final TestTime testTime;

    @Autowired
    public TestPoints(PointAccountRepository accounts, PointLotRepository lots, PointLedgerRepository ledger,
            TransactionTemplate transactions, TestTime testTime) {
        this.accounts = accounts;
        this.lots = lots;
        this.ledger = ledger;
        this.transactions = transactions;
        this.testTime = testTime;
    }

    /** 적립하고 만든 Lot의 ID를 돌려준다. */
    public long earn(long memberId, long amount, Instant expiresAt) {
        return transactions.execute(status -> {
            Instant now = testTime.now();
            Money money = Money.won(amount);
            PointAccount account = accounts.findForUpdate(memberId)
                    .orElseGet(() -> accounts.save(PointAccount.open(memberId, now)));
            account.credit(money, now);
            String earnRef = "test-" + UUID.randomUUID();
            PointLot lot = lots.save(PointLot.earn(memberId, earnRef, money, expiresAt, now));
            ledger.save(PointLedgerEntry.earn(memberId, money, earnRef, now));
            return lot.id();
        });
    }
}
