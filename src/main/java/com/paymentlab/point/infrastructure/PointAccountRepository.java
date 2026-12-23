package com.paymentlab.point.infrastructure;

import com.paymentlab.point.domain.PointAccount;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PointAccountRepository extends JpaRepository<PointAccount, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from PointAccount e where e.memberId = :memberId")
    Optional<PointAccount> findForUpdate(@Param("memberId") long memberId);

    /**
     * 계정이 없으면 0 잔액으로 만든다. 이미 있으면 바꾸지 않는다.
     * 네이티브 문장이라 영속성 컨텍스트를 거치지 않으므로, 계정 엔티티는 이 호출 뒤에 읽는다.
     */
    @Modifying
    @Query(value = "INSERT INTO point_account (member_id, balance, reserved, version, created_at, updated_at)"
            + " VALUES (:memberId, 0, 0, 0, :now, :now) ON DUPLICATE KEY UPDATE member_id = member_id",
            nativeQuery = true)
    void insertIfAbsent(@Param("memberId") long memberId, @Param("now") Instant now);
}
