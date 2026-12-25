package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ImportFileTest {

    @Test
    void noteStuckRejectsBlankReasonAndNonLoadingFile() {
        // 상태가 비어 있는(LOADING이 아닌) 파일
        ImportFile file = new ImportFile();

        for (String reason : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> file.noteStuck(reason)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> file.noteStuck("MALFORMED_ROW")).isInstanceOf(IllegalStateException.class);
    }
}
