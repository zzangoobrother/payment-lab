package com.paymentlab.settlement.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SqlBatchesTest {

    @Test
    void splitsKeepingOrder() {
        int[] sizes = {0, 1, 500, 501, 1001};
        int[] batches = {0, 1, 1, 2, 3};
        for (int i = 0; i < sizes.length; i++) {
            List<Integer> items = IntStream.range(0, sizes[i]).boxed().toList();

            List<List<Integer>> split = SqlBatches.split(items);

            assertThat(split).as("%d개", sizes[i]).hasSize(batches[i])
                    .allSatisfy(batch -> assertThat(batch).hasSizeBetween(1, SqlBatches.SIZE));
            assertThat(split.stream().flatMap(List::stream).toList()).containsExactlyElementsOf(items);
        }
    }
}
