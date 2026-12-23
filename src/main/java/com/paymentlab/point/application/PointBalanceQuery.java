package com.paymentlab.point.application;

import com.paymentlab.point.domain.PointAccount;
import com.paymentlab.point.domain.PointLot;
import com.paymentlab.point.infrastructure.PointAccountRepository;
import com.paymentlab.point.infrastructure.PointLotRepository;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 잔액 조회. 잠그지 않는다. */
@Service
public class PointBalanceQuery {

    private final PointAccountRepository accounts;
    private final PointLotRepository lots;

    public PointBalanceQuery(PointAccountRepository accounts, PointLotRepository lots) {
        this.accounts = accounts;
        this.lots = lots;
    }

    /** 계정과 Lot을 같은 스냅숏에서 읽도록 REPEATABLE_READ를 쓴다. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PointBalanceView view(long memberId, Instant now) {
        Optional<PointAccount> account = accounts.findById(memberId);
        List<PointLot> owned = lots.findByMemberIdOrderByExpiresAtAscIdAsc(memberId);
        Money spendable = Money.sum(owned.stream()
                .filter(lot -> !lot.isExpiredAt(now))
                .map(PointLot::spendable)
                .toList());
        return new PointBalanceView(memberId,
                account.map(PointAccount::balance).orElse(Money.ZERO),
                account.map(PointAccount::reserved).orElse(Money.ZERO),
                account.map(PointAccount::available).orElse(Money.ZERO),
                spendable,
                owned.stream()
                        .map(lot -> new PointBalanceView.LotView(lot.id(), lot.earnRef(), lot.earnedAmount(),
                                lot.remaining(), lot.reserved(), lot.expiresAt()))
                        .toList());
    }
}
