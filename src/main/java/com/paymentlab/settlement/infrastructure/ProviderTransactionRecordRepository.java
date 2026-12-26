package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.ProviderTransactionRecord;
import jakarta.persistence.QueryHint;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.hibernate.jpa.HibernateHints;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

/**
 * 대사가 읽는 조회는 LOADED 파일의 레코드만 돌려줘야 하며 이름에 Loaded를 넣는다(설계 5.5).
 */
public interface ProviderTransactionRecordRepository extends JpaRepository<ProviderTransactionRecord, Long> {

    /** 파일 상태와 무관한 유일 키 조회. 적재는 묶음 조회를 쓰고, 이것은 테스트가 쓴다. */
    Optional<ProviderTransactionRecord> findByProviderAndKindAndExtTxId(String provider, String kind,
            String extTxId);

    /**
     * 파일 상태와 무관한 유일 키 묶음 조회. 적재만 쓴다. 인덱스를 정하려고 native다({@link SqlBatches}). 공간 힌트가
     * 있어 파생 조회처럼 이 테이블의 변경만 flush한다.
     */
    @Query(value = "select * from provider_transaction_record force index (uk_provider_transaction)"
            + " where provider = :provider and kind = :kind and ext_tx_id in (:extTxIds)", nativeQuery = true)
    @QueryHints(@QueryHint(name = HibernateHints.HINT_NATIVE_SPACES, value = "provider_transaction_record"))
    List<ProviderTransactionRecord> findByProviderAndKindAndExtTxIdIn(@Param("provider") String provider,
            @Param("kind") String kind, @Param("extTxIds") Collection<String> extTxIds);

    @Query("select r from ProviderTransactionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED order by r.id")
    List<ProviderTransactionRecord> findAllLoaded();

    @Query("select r from ProviderTransactionRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.importFileId in :importFileIds order by r.id")
    List<ProviderTransactionRecord> findLoadedByImportFileIds(@Param("importFileIds") Collection<Long> importFileIds);

    /** 중단된 파일을 거부로 돌릴 때만 쓴다. 원천 레코드를 지우는 곳은 그 한 곳뿐이다. */
    @Modifying
    @Query("delete from ProviderTransactionRecord r where r.importFileId = :importFileId")
    int deleteByImportFileId(@Param("importFileId") long importFileId);
}
