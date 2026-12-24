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

    /** 전송 대상(CREATED, UNKNOWN)의 id. 이전 영업일에 확정하지 못한 청구도 함께 고른다. */
    @Query("select r.id from AcquisitionRequest r where r.provider = :provider"
            + " and r.status in (com.paymentlab.settlement.domain.AcquisitionRequestStatus.CREATED,"
            + " com.paymentlab.settlement.domain.AcquisitionRequestStatus.UNKNOWN)"
            + " and r.businessDate <= :upTo order by r.id")
    List<Long> findSubmittableIds(@Param("provider") String provider, @Param("upTo") LocalDate upTo);
}
