package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.AcquisitionRecord;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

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
}
