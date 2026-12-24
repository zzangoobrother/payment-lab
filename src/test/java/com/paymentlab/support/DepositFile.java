package com.paymentlab.support;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/** 은행 입금 파일(설계 5.4)을 만드는 테스트 도우미. 입금은 결제사가 내보내지 않아 테스트가 직접 만든다. */
public final class DepositFile {

    private final CsvTamper csv;
    private final LocalDate actualDate;

    private DepositFile(String bankAccountRef, LocalDate actualDate) {
        this.actualDate = actualDate;
        this.csv = CsvTamper.of(("HEADER,DEPOSITS," + bankAccountRef + "," + actualDate + ",FINAL\n"
                + "bankTransactionId,payoutRef,actualDate,amount\nTRAILER,0,0\n").getBytes(StandardCharsets.UTF_8));
    }

    public static DepositFile of(String bankAccountRef, LocalDate actualDate) {
        return new DepositFile(bankAccountRef, actualDate);
    }

    public DepositFile row(String bankTransactionId, String payoutRef, long amount) {
        csv.addRow(List.of(bankTransactionId, payoutRef, actualDate.toString(), Long.toString(amount)));
        return this;
    }

    public byte[] build() {
        return csv.build();
    }
}
