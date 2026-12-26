package com.paymentlab.settlement.infrastructure;

import com.paymentlab.settlement.domain.DepositRecord;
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
public interface DepositRecordRepository extends JpaRepository<DepositRecord, Long> {

    /** 파일 상태와 무관한 유일 키 조회. 적재만 쓴다. */
    Optional<DepositRecord> findByBankAccountRefAndBankTransactionId(String bankAccountRef,
            String bankTransactionId);

    @Query("select r from DepositRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.id = :id")
    Optional<DepositRecord> findLoadedById(@Param("id") long id);

    @Query("select r from DepositRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.bankAccountRef = :bankAccountRef and r.bankTransactionId = :bankTransactionId")
    Optional<DepositRecord> findLoadedByKey(@Param("bankAccountRef") String bankAccountRef,
            @Param("bankTransactionId") String bankTransactionId);

    /** 그 계좌의 거래 ID들에 해당하는 것. 순서는 정하지 않는다. bankTransactionIds는 {@link SqlBatches#SIZE}개까지다. 인덱스를 정하려고 native다. */
    @Query(value = "select straight_join r.* from deposit_record r"
            + " force index (uk_deposit_record_bank_transaction)"
            + " join import_file f on f.id = r.import_file_id"
            + " where f.status = 'LOADED' and r.bank_account_ref = :bankAccountRef"
            + " and r.bank_transaction_id in (:bankTransactionIds)", nativeQuery = true)
    List<DepositRecord> findLoadedByKeys(@Param("bankAccountRef") String bankAccountRef,
            @Param("bankTransactionIds") Collection<String> bankTransactionIds);

    @Query("select r from DepositRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.importFileId in :importFileIds order by r.id")
    List<DepositRecord> findLoadedByImportFileIds(@Param("importFileIds") Collection<Long> importFileIds);

    @Query("select r from DepositRecord r, ImportFile f where f.id = r.importFileId"
            + " and f.status = com.paymentlab.settlement.domain.ImportFileStatus.LOADED"
            + " and r.payoutRef = :payoutRef order by r.id")
    List<DepositRecord> findLoadedByPayoutRef(@Param("payoutRef") String payoutRef);

    /** 중단된 파일을 거부로 돌릴 때만 쓴다. 원천 레코드를 지우는 곳은 그 한 곳뿐이다. */
    @Modifying
    @Query("delete from DepositRecord r where r.importFileId = :importFileId")
    int deleteByImportFileId(@Param("importFileId") long importFileId);
}
