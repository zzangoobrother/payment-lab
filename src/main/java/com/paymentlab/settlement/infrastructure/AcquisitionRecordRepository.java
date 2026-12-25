package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.AcquisitionRecord;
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
public interface AcquisitionRecordRepository extends JpaRepository<AcquisitionRecord, Long> {

    /** 파일 상태와 무관한 유일 키 조회. 적재만 쓴다. */
    Optional<AcquisitionRecord> findByProviderAndExternalAcquisitionId(String provider,
            String externalAcquisitionId);

    @Query("select r from AcquisitionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED order by r.id")
    List<AcquisitionRecord> findAllLoaded();

    @Query("select r from AcquisitionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.importFileId in :importFileIds order by r.id")
    List<AcquisitionRecord> findLoadedByImportFileIds(@Param("importFileIds") Collection<Long> importFileIds);

    @Query("select r from AcquisitionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.provider = :provider and r.externalAcquisitionId = :externalAcquisitionId")
    Optional<AcquisitionRecord> findLoadedByKey(@Param("provider") String provider,
            @Param("externalAcquisitionId") String externalAcquisitionId);

    @Query("select r from AcquisitionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.provider = :provider and r.requestId = :requestId order by r.id")
    List<AcquisitionRecord> findLoadedByProviderAndRequestId(@Param("provider") String provider,
            @Param("requestId") String requestId);

    /** 그 지급 그룹을 가리키는 ACQUIRED 결과. 적재 순이다. */
    @Query("select r from AcquisitionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.provider = :provider and r.payoutGroupId = :payoutGroupId and r.status = 'ACQUIRED'"
            + " order by r.id")
    List<AcquisitionRecord> findLoadedAcquiredByProviderAndPayoutGroupId(@Param("provider") String provider,
            @Param("payoutGroupId") String payoutGroupId);

    /** 그 매입 영업일의 ACQUIRED 결과가 가리키는 지급 그룹 ID. V10 전에 적재한 행은 그룹 ID가 없다. */
    @Query("select distinct r.payoutGroupId from AcquisitionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.provider = :provider and r.businessDate = :businessDate and r.status = 'ACQUIRED'"
            + " and r.payoutGroupId is not null")
    List<String> findLoadedAcquiredPayoutGroupIds(@Param("provider") String provider,
            @Param("businessDate") LocalDate businessDate);

    @Query("select r from AcquisitionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED and r.id = :id")
    Optional<AcquisitionRecord> findLoadedById(@Param("id") long id);

    /** 중단된 파일을 거부로 돌릴 때만 쓴다. 원천 레코드를 지우는 곳은 그 한 곳뿐이다. */
    @Modifying
    @Query("delete from AcquisitionRecord r where r.importFileId = :importFileId")
    int deleteByImportFileId(@Param("importFileId") long importFileId);
}
