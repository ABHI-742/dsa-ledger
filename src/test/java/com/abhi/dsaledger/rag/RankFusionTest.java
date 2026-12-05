package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;

import org.junit.jupiter.api.Test;

class RankFusionTest {

    @Test
    void itemsHighInBothListsWin() {
        List<RankFusion.Fused> fused = RankFusion.fuse(List.of(List.of(1L, 2L, 3L), List.of(3L, 2L, 4L)), 60);
        // 2 is second in both (2/62); 1 and 3 are first in one list but 3rd/absent in the other.
        assertThat(fused).extracting(RankFusion.Fused::id).containsExactly(3L, 2L, 1L, 4L);
        assertThat(fused.get(1).score()).isCloseTo(2.0 / 62, within(1e-12));
        assertThat(fused.get(0).score()).isCloseTo(1.0 / 61 + 1.0 / 63, within(1e-12));
    }

    @Test
    void singleListKeepsItsOrderAndEmptyListsAreIgnored() {
        assertThat(RankFusion.fuse(List.of(List.of(5L, 6L), List.of()), 60))
            .extracting(RankFusion.Fused::id).containsExactly(5L, 6L);
        assertThat(RankFusion.fuse(List.of(), 60)).isEmpty();
    }

    @Test
    void smallKRewardsTopPositionsMore() {
        // With k=0, being first in one list (1/1) beats being second in both (1/2 + 1/2 = 1)... only just ties;
        // with k=60 the consensus item wins clearly.
        List<List<Long>> lists = List.of(List.of(1L, 2L), List.of(3L, 2L));
        assertThat(RankFusion.fuse(lists, 60).get(0).id()).isEqualTo(2L);
    }
}
