package com.paymentlab.settlement.domain;

import com.paymentlab.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 은행 입금 파일의 행 하나(설계 5.4). 은행 거래마다 하나이며 적재 뒤 수정하지 않는다. */
@Entity
@Table(name = "deposit_record")
public class DepositRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "bank_account_ref", nullable = false, updatable = false, length = 32)
    private String bankAccountRef;

    @Column(name = "bank_transaction_id", nullable = false, updatable = false, length = 64)
    private String bankTransactionId;

    /** 은행이 준 값 그대로다. 약속한 형식({@link PayoutRef})이 아닐 수 있다. */
    @Column(name = "payout_ref", nullable = false, updatable = false, length = 255)
    private String payoutRef;

    @Column(name = "actual_date", nullable = false, updatable = false)
    private LocalDate actualDate;

    @Column(nullable = false, updatable = false)
    private Money amount;

    @Column(name = "import_file_id", nullable = false, updatable = false)
    private long importFileId;

    @Column(name = "line_no", nullable = false, updatable = false)
    private int lineNo;

    protected DepositRecord() {
    }

    public DepositRecord(String bankAccountRef, String bankTransactionId, String payoutRef, LocalDate actualDate,
            Money amount, long importFileId, int lineNo) {
        this.bankAccountRef = bankAccountRef;
        this.bankTransactionId = bankTransactionId;
        this.payoutRef = payoutRef;
        this.actualDate = actualDate;
        this.amount = amount;
        this.importFileId = importFileId;
        this.lineNo = lineNo;
    }

    /** 이 파일의 이 줄이 넣은 행이면 true. */
    public boolean isFrom(long importFileId, int lineNo) {
        return this.importFileId == importFileId && this.lineNo == lineNo;
    }

    /** 유일 키와 금액을 뺀 업무 필드 중 값이 다른 것의 이름. */
    public List<String> differingFields(String payoutRef, LocalDate actualDate) {
        List<String> names = new ArrayList<>();
        if (!this.payoutRef.equals(payoutRef)) {
            names.add("payoutRef");
        }
        if (!this.actualDate.equals(actualDate)) {
            names.add("actualDate");
        }
        return names;
    }

    public Long id() {
        return id;
    }

    public String bankAccountRef() {
        return bankAccountRef;
    }

    public String bankTransactionId() {
        return bankTransactionId;
    }

    public String payoutRef() {
        return payoutRef;
    }

    public LocalDate actualDate() {
        return actualDate;
    }

    public Money amount() {
        return amount;
    }

    public long importFileId() {
        return importFileId;
    }

    public int lineNo() {
        return lineNo;
    }
}
