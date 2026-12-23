package com.paymentlab.point.application;

import com.paymentlab.point.domain.PointAccount;
import com.paymentlab.point.domain.PointLedgerEntry;
import com.paymentlab.point.domain.PointLot;
import com.paymentlab.point.infrastructure.PointAccountRepository;
import com.paymentlab.point.infrastructure.PointLedgerRepository;
import com.paymentlab.point.infrastructure.PointLotRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 포인트 적립(설계 5.8). 호출자 트랜잭션에 참여한다.
 * 같은 earnRef의 동시 적립은 point_lot의 유일 제약에서 한 건만 성공한다. 위반은 그대로 전파하므로,
 * 호출자가 롤백한 뒤 새 트랜잭션에서 다시 부르면 재생 판정으로 끝난다.
 */
@Service
public class PointEarnService {

    /** 신규 적립의 만료 시각이 현재 이후가 아니다. */
    public static class PastExpiryException extends IllegalArgumentException {

        PastExpiryException() {
            super("만료 시각은 현재 이후여야 합니다");
        }
    }

    /** 적립하면 잔액이 long 범위를 넘는다. */
    public static class BalanceLimitExceededException extends RuntimeException {

        BalanceLimitExceededException() {
            super("포인트 잔액 한도를 넘는 적립입니다");
        }
    }

    private final PointAccountRepository accounts;
    private final PointLotRepository lots;
    private final PointLedgerRepository ledger;

    public PointEarnService(PointAccountRepository accounts, PointLotRepository lots, PointLedgerRepository ledger) {
        this.accounts = accounts;
        this.lots = lots;
        this.ledger = ledger;
    }

    /**
     * 호출자 트랜잭션은 READ_COMMITTED여야 한다. 한도 초과로 판정하기 전의 earnRef 재조회가, 계정 잠금을
     * 기다리는 동안 다른 트랜잭션이 커밋한 Lot을 볼 수 있어야 하기 때문이다.
     *
     * @throws EarnConflictException 같은 earnRef가 다른 내용으로 이미 적립된 경우
     * @throws PastExpiryException 신규 적립의 만료 시각이 현재 이후가 아닌 경우
     * @throws BalanceLimitExceededException 신규 적립 뒤 잔액이 long 범위를 넘는 경우
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public EarnResult earn(EarnCommand command, Instant now) {
        Instant expiresAt = command.expiresAt().truncatedTo(ChronoUnit.MICROS);
        Instant at = now.truncatedTo(ChronoUnit.MICROS);
        // 재생 판정이 유효기간 검사보다 먼저다. 적립 뒤 만료된 요청의 재전송도 기존 결과를 받는다
        Optional<PointLot> existing = lots.findByEarnRef(command.earnRef());
        if (existing.isPresent()) {
            return replay(existing.get(), command, expiresAt);
        }
        if (!expiresAt.isAfter(at)) {
            throw new PastExpiryException();
        }
        // 최초 적립이 동시에 와도 계정은 하나여야 하므로, 삽입(중복 무시) 뒤에 처음으로 읽어 잠근다
        accounts.insertIfAbsent(command.memberId(), at);
        PointAccount account = accounts.findForUpdate(command.memberId())
                .orElseThrow(() -> new IllegalStateException("삽입한 포인트 계정을 찾을 수 없습니다"));
        if (!account.canCredit(command.amount())) {
            // 같은 earnRef의 동시 요청이 먼저 커밋해 한도를 채웠을 수 있다. 재생·충돌 판정이 한도 검사보다 먼저다
            PointLot committed = lots.findByEarnRef(command.earnRef())
                    .orElseThrow(BalanceLimitExceededException::new);
            return replay(committed, command, expiresAt);
        }
        PointLot lot = lots.save(PointLot.earn(command.memberId(), command.earnRef(), command.amount(),
                expiresAt, at));
        ledger.save(PointLedgerEntry.earn(command.memberId(), command.amount(), command.earnRef(), at));
        account.credit(command.amount(), at);
        return new EarnResult(lot.id(), lot.memberId(), lot.earnedAmount(), lot.expiresAt(), false);
    }

    private static EarnResult replay(PointLot lot, EarnCommand command, Instant expiresAt) {
        if (lot.memberId() != command.memberId() || !lot.earnedAmount().equals(command.amount())
                || !lot.expiresAt().equals(expiresAt)) {
            throw new EarnConflictException();
        }
        return new EarnResult(lot.id(), lot.memberId(), lot.earnedAmount(), lot.expiresAt(), true);
    }
}
