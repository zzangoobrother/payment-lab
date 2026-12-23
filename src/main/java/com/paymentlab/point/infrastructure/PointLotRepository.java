package com.paymentlab.point.infrastructure;

import com.paymentlab.point.domain.PointLot;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 잠금 조회는 호출자가 그 회원의 point_account 행을 먼저 잠근 뒤에 부른다.
 * 네이티브 조회는 이미 영속성 컨텍스트에 있는 엔티티를 새로 읽은 값으로 덮지 않으므로,
 * 같은 트랜잭션에서 잠금 전에 Lot을 읽지 않는다.
 */
public interface PointLotRepository extends JpaRepository<PointLot, Long> {

    /**
     * 잠금 순서는 인덱스 스캔 순서다. 만료·가용 필터는 메모리에서 한다.
     * SQL에 expires_at 조건을 넣으면 (member_id, expires_at, id) 인덱스를 타고 만료일 순서로 잠근다.
     */
    String LOCK_ALL_OF_MEMBER_SQL = "SELECT * FROM point_lot FORCE INDEX (idx_point_lot_member_id)"
            + " WHERE member_id = :memberId ORDER BY id FOR UPDATE";

    /** PK를 강제해 전체 스캔으로 무관한 Lot까지 잠그지 않게 한다. 다른 회원의 Lot은 결과에서 빠진다. */
    String LOCK_BY_IDS_SQL = "SELECT * FROM point_lot FORCE INDEX (PRIMARY)"
            + " WHERE id IN (:ids) AND member_id = :memberId ORDER BY id FOR UPDATE";

    @Query(value = LOCK_ALL_OF_MEMBER_SQL, nativeQuery = true)
    List<PointLot> findAllOfMemberForUpdate(@Param("memberId") long memberId);

    @Query(value = LOCK_BY_IDS_SQL, nativeQuery = true)
    List<PointLot> findAllOfMemberByIdInForUpdate(@Param("memberId") long memberId,
            @Param("ids") Collection<Long> ids);

    Optional<PointLot> findByEarnRef(String earnRef);

    /** 조회용. 잠그지 않는다. */
    List<PointLot> findByMemberIdOrderByExpiresAtAscIdAsc(long memberId);
}
