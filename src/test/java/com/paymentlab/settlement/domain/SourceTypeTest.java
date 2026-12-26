package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class SourceTypeTest {

    /** 적재의 상충 이슈, 원천 도착 이슈, 마감의 이슈 수집이 같은 단계를 봐야 열린 이슈가 마감을 막는다. */
    @Test
    void stageOfEachSource() {
        assertThat(Arrays.stream(SourceType.values()).map(type -> type.stage()))
                .containsExactly(IssueStage.AUTHORIZATION, IssueStage.ACQUISITION, IssueStage.DEPOSIT,
                        IssueStage.DEPOSIT);
    }
}
