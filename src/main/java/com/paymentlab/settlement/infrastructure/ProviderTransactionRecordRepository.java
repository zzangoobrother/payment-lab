package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.ProviderTransactionRecord;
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
public interface ProviderTransactionRecordRepository extends JpaRepository<ProviderTransactionRecord, Long> {

    /** 파일 상태와 무관한 유일 키 조회. 적재만 쓴다. */
    Optional<ProviderTransactionRecord> findByProviderAndKindAndExtTxId(String provider, String kind,
            String extTxId);

    @Query("select r from ProviderTransactionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED order by r.id")
    List<ProviderTransactionRecord> findAllLoaded();

    @Query("select r from ProviderTransactionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.importFileId in :importFileIds order by r.id")
    List<ProviderTransactionRecord> findLoadedByImportFileIds(@Param("importFileIds") Collection<Long> importFileIds);

    @Query("select r from ProviderTransactionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.provider = :provider and r.kind = :kind and r.merchantRequestId = :merchantRequestId"
            + " order by r.id")
    List<ProviderTransactionRecord> findLoadedByKey(@Param("provider") String provider, @Param("kind") String kind,
            @Param("merchantRequestId") String merchantRequestId);

    /** 중단된 파일을 거부로 돌릴 때만 쓴다. 원천 레코드를 지우는 곳은 그 한 곳뿐이다. */
    @Modifying
    @Query("delete from ProviderTransactionRecord r where r.importFileId = :importFileId")
    int deleteByImportFileId(@Param("importFileId") long importFileId);
}
