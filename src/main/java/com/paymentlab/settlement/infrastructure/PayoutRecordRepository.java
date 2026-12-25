package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.PayoutRecord;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 대사가 읽는 조회는 LOADED 파일의 레코드만 돌려줘야 하며 이름에 Loaded를 넣는다(설계 5.5).
 */
public interface PayoutRecordRepository extends JpaRepository<PayoutRecord, Long> {

    /** 파일 상태와 무관한 유일 키 조회. 적재만 쓴다. */
    Optional<PayoutRecord> findByProviderAndPayoutGroupId(String provider, String payoutGroupId);

    @Query("select r from PayoutRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.provider = :provider and r.payoutGroupId = :payoutGroupId")
    Optional<PayoutRecord> findLoadedByKey(@Param("provider") String provider,
            @Param("payoutGroupId") String payoutGroupId);

    @Query("select r from PayoutRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.importFileId in :importFileIds order by r.id")
    List<PayoutRecord> findLoadedByImportFileIds(@Param("importFileIds") Collection<Long> importFileIds);

    @Query("select r from PayoutRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.provider = :provider and r.businessDate = :businessDate order by r.id")
    List<PayoutRecord> findLoadedByProviderAndBusinessDate(@Param("provider") String provider,
            @Param("businessDate") LocalDate businessDate);

    /** 중단된 파일을 거부로 돌릴 때만 쓴다. 원천 레코드를 지우는 곳은 그 한 곳뿐이다. */
    @Modifying
    @Query("delete from PayoutRecord r where r.importFileId = :importFileId")
    int deleteByImportFileId(@Param("importFileId") long importFileId);
}
