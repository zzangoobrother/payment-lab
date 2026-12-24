package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** 이슈 source_ref 인코딩(설계 5.7). */
class SourceRefTest {

    @Test
    void joinsPartsAndEscapesPercentAndColon() {
        assertThat(SourceRef.of("AUTH", "A", "a:b%c")).isEqualTo("AUTH:A:a%3Ab%25c");
        assertThat(SourceRef.of("X", "a:b", "c")).isNotEqualTo(SourceRef.of("X", "a", "b:c"));
    }

    @Test
    void longestAllowedConflictRefFits() {
        String ref = SourceRef.of("SRC", "TRANSACTIONS", "P".repeat(16), "CANCEL", ":".repeat(64),
                Long.MAX_VALUE, Integer.MAX_VALUE);

        assertThat(ref).hasSizeLessThanOrEqualTo(400);
    }

    @Test
    void rejectsRefLongerThanColumn() {
        assertThat(SourceRef.of("X", "a".repeat(398))).hasSize(400);
        assertThatThrownBy(() -> SourceRef.of("X", "a".repeat(399))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void partsRestoresOriginalValues() {
        String ref = SourceRef.of("AUTH", "a:b", "100%", "%3A", "%25", "", 7L);

        assertThat(SourceRef.parts(ref)).containsExactly("AUTH", "a:b", "100%", "%3A", "%25", "", "7");
    }
}
