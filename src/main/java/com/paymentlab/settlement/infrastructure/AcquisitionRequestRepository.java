package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.AcquisitionRequest;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AcquisitionRequestRepository extends JpaRepository<AcquisitionRequest, Long> {

    Optional<AcquisitionRequest> findByPaymentEntryId(long paymentEntryId);

    List<AcquisitionRequest> findByRequestIdIn(Collection<String> requestIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AcquisitionRequest r where r.id = :id")
    Optional<AcquisitionRequest> findByIdForUpdate(@Param("id") long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AcquisitionRequest r where r.provider = :provider and r.requestId = :requestId")
    Optional<AcquisitionRequest> findByProviderAndRequestIdForUpdate(@Param("provider") String provider,
            @Param("requestId") String requestId);

    /**
     * 전송 대상(CREATED, UNKNOWN)의 id를 보낼 순서대로 준다. 이전 영업일에 확정하지 못한 청구도 함께 고른다.
     * 보낸 적 없는 청구를 id 순으로 먼저, 그다음 보낸 적 있는 청구를 마지막 전송이 이른 순(같으면 id 순)으로 둔다.
     * 그래서 몇 건만 계속 응답이 없어도 다른 청구가 전송 기회를 잃지 않는다(4d 설계 5.5).
     */
    @Query("select r.id from AcquisitionRequest r where r.provider = :provider"
            + " and r.status in (com.paymentlab.settlement.domain.AcquisitionRequestStatus.CREATED,"
            + " com.paymentlab.settlement.domain.AcquisitionRequestStatus.UNKNOWN)"
            + " and r.businessDate <= :upTo"
            // 보낸 적 없는 청구의 submittedAt은 null이라 그 안에서는 id 순이다
            + " order by case when r.submitCount = 0 then 0 else 1 end, r.submittedAt, r.id")
    List<Long> findSubmittableIds(@Param("provider") String provider, @Param("upTo") LocalDate upTo);
}
