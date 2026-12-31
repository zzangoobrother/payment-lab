package com.paymentlab.ops.application;

import com.paymentlab.point.application.EarnCommand;
import com.paymentlab.point.application.EarnConflictException;
import com.paymentlab.point.application.EarnResult;
import com.paymentlab.point.application.PointBalanceQuery;
import com.paymentlab.point.application.PointBalanceView;
import com.paymentlab.point.application.PointEarnService;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 운영 포인트 적립·조회. 적립의 트랜잭션 경계와 충돌·교착 재시도를 맡는다. */
@Service
public class OpsPointService {

    private static final String EARN_REF_CONSTRAINT = "uk_point_lot_earn_ref";

    /** MySQL의 교착 오류 번호(ER_LOCK_DEADLOCK). */
    private static final int MYSQL_DEADLOCK = 1213;
    /** 원인이 섞여도 적립 트랜잭션을 이 횟수까지만 연다. */
    private static final int MAX_EARN_ATTEMPTS = 3;

    private final OpsPointEarnTransaction earnTransaction;
    private final PointBalanceQuery balanceQuery;
    private final Clock clock;

    public OpsPointService(OpsPointEarnTransaction earnTransaction, PointBalanceQuery balanceQuery, Clock clock) {
        this.earnTransaction = earnTransaction;
        this.balanceQuery = balanceQuery;
        this.clock = clock;
    }

    /**
     * 적립이 다음 두 가지로 실패하면 새 트랜잭션에서 다시 부른다. 합쳐서 최대 3번이며 기다리지 않는다.
     *
     * <ul>
     * <li>earnRef 유일 제약 위반: 같은 earnRef의 동시 요청에서 진 쪽이다. 이긴 쪽이 커밋한 뒤이므로
     * 다시 부르면 재생 판정으로 끝난다.</li>
     * <li>MySQL 교착: 같은 earnRef를 넣은 트랜잭션이 롤백되면, 기다리던 서로 다른 회원의 적립들이 교착에
     * 빠질 수 있다. 희생자는 트랜잭션 전체가 롤백되므로 다시 불러도 두 번 적립되지 않는다. 이긴 쪽이
     * 커밋하기 전에 다시 들어가면 이어서 유일 제약 위반을 받을 수 있어 한 번의 재시도로는 모자란다.</li>
     * </ul>
     *
     * 잠금 대기 시간 초과는 이미 오래 기다렸으므로 다시 시도하지 않는다. 시도마다 트랜잭션이 새로 열려야
     * 하므로 바깥 트랜잭션 안에서는 부를 수 없다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public EarnResult earn(EarnCommand command, String operatorId) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try {
            return earnWithRetry(command, operatorId, now);
        } catch (EarnConflictException e) {
            throw new OpsException(OpsErrorCode.EARN_REF_CONFLICT);
        } catch (PointEarnService.PastExpiryException e) {
            throw new OpsException(OpsErrorCode.INVALID_REQUEST);
        } catch (PointEarnService.BalanceLimitExceededException e) {
            throw new OpsException(OpsErrorCode.POINT_BALANCE_LIMIT_EXCEEDED);
        }
    }

    private EarnResult earnWithRetry(EarnCommand command, String operatorId, Instant now) {
        for (int attempt = 1; ; attempt++) {
            try {
                return earnTransaction.earn(command, operatorId, now);
            } catch (RuntimeException e) {
                if (attempt >= MAX_EARN_ATTEMPTS || !isRetryable(e)) {
                    throw e;
                }
            }
        }
    }

    public PointBalanceView balance(long memberId) {
        return balanceQuery.view(memberId, clock.instant());
    }

    private static boolean isRetryable(RuntimeException error) {
        return (error instanceof DataIntegrityViolationException && isEarnRefConflict(error)) || isDeadlock(error);
    }

    /** 원인 체인의 SQL 오류 번호가 교착일 때만 true. */
    private static boolean isDeadlock(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getErrorCode() == MYSQL_DEADLOCK) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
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
