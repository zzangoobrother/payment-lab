package com.paymentlab.ops.application;

import com.paymentlab.point.application.EarnCommand;
import com.paymentlab.point.application.EarnConflictException;
import com.paymentlab.point.application.EarnResult;
import com.paymentlab.point.application.PointBalanceQuery;
import com.paymentlab.point.application.PointBalanceView;
import com.paymentlab.point.application.PointEarnService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 운영 포인트 적립·조회. 적립의 트랜잭션 경계와 earnRef 충돌 재판정을 맡는다. */
@Service
public class OpsPointService {

    private static final String EARN_REF_CONSTRAINT = "uk_point_lot_earn_ref";

    private final OpsPointEarnTransaction earnTransaction;
    private final PointBalanceQuery balanceQuery;
    private final Clock clock;

    public OpsPointService(OpsPointEarnTransaction earnTransaction, PointBalanceQuery balanceQuery, Clock clock) {
        this.earnTransaction = earnTransaction;
        this.balanceQuery = balanceQuery;
        this.clock = clock;
    }

    /**
     * 같은 earnRef의 동시 요청에서 진 쪽은 유일 제약 위반으로 롤백된다. 그때는 이긴 쪽이 커밋한 뒤이므로
     * 새 트랜잭션에서 한 번 더 부르면 재생 판정으로 끝난다. 그래서 바깥 트랜잭션 안에서는 부를 수 없다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public EarnResult earn(EarnCommand command, String operatorId) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try {
            try {
                return earnTransaction.earn(command, operatorId, now);
            } catch (DataIntegrityViolationException e) {
                if (!isEarnRefConflict(e)) {
                    throw e;
                }
                return earnTransaction.earn(command, operatorId, now);
            }
        } catch (EarnConflictException e) {
            throw new OpsException(OpsErrorCode.EARN_REF_CONFLICT);
        } catch (PointEarnService.PastExpiryException e) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        } catch (PointEarnService.BalanceLimitExceededException e) {
            throw new OpsException(OpsErrorCode.POINT_BALANCE_LIMIT_EXCEEDED);
        }
    }

    public PointBalanceView balance(long memberId) {
        return balanceQuery.view(memberId, clock.instant());
    }

    /** 원인 체인에서 Hibernate 제약 위반을 찾아 earn_ref 유일 제약일 때만 true. */
    private static boolean isEarnRefConflict(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof ConstraintViolationException violation) {
                String name = violation.getConstraintName();
                return name != null
                        && (name.equals(EARN_REF_CONSTRAINT) || name.endsWith("." + EARN_REF_CONSTRAINT));
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
