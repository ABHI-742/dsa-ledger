package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.abhi.dsaledger.ai.HashingEmbeddingClient;
import com.abhi.dsaledger.ai.Reranker;
import com.abhi.dsaledger.rag.ChunkStore.Ranked;
import com.abhi.dsaledger.rag.ChunkStore.StoredChunk;
import com.abhi.dsaledger.rag.HybridRetriever.Hit;
import com.abhi.dsaledger.rag.HybridRetriever.Mode;
import org.junit.jupiter.api.Test;

class HybridRetrieverRerankTest {

    /** Scores a passage by the number in its text, so the test controls the reranked order. */
    static final class ByNumber implements Reranker {
        final AtomicInteger calls = new AtomicInteger();
        final List<Integer> batchSizes = new ArrayList<>();

        @Override
        public List<Double> score(String question, List<String> passages) {
            calls.incrementAndGet();
            batchSizes.add(passages.size());
            return passages.stream().map(p -> Double.parseDouble(p.replaceAll("\\D", ""))).toList();
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public String name() {
            return "by-number";
        }
    }

    /** 30 chunks; the first stage ranks them 1..30, and chunk i's text is "passage i". */
    private static ChunkStore store() {
        ChunkStore store = mock(ChunkStore.class);
        List<Ranked> ranking = new ArrayList<>();
        Map<Long, StoredChunk> chunks = new LinkedHashMap<>();
        for (long i = 1; i <= 30; i++) {
            ranking.add(new Ranked(i, 1.0 / i));
            chunks.put(i, new StoredChunk(i, 1, "Lecture", null, (int) i, 0, "passage " + i));
        }
        when(store.textRanking(anyString(), anyInt(), any())).thenAnswer(inv -> ranking.subList(0, inv.getArgument(1)));
        when(store.fetch(any())).thenAnswer(inv -> {
            Map<Long, StoredChunk> out = new LinkedHashMap<>();
            for (Object id : (Iterable<?>) inv.getArgument(0)) {
                out.put((Long) id, chunks.get(id));
            }
            return out;
        });
        return store;
    }

    @Test
    void theRerankerReordersTheBestCandidatesAndKeepsTheTopK() {
        ByNumber reranker = new ByNumber();
        HybridRetriever retriever = new HybridRetriever(store(), new HashingEmbeddingClient(384), reranker, 20);

        List<Hit> hits = retriever.retrieve("q", null, 3, null, Mode.TEXT);

        // It saw the first stage's best 20 (not 3, not 30), in one call, and put the highest scores first.
        assertThat(reranker.batchSizes).containsExactly(20);
        assertThat(hits).extracting(h -> h.chunk().chunkId()).containsExactly(20L, 19L, 18L);
        assertThat(hits).extracting(Hit::rerankScore).containsExactly(20.0, 19.0, 18.0);
        assertThat(hits.get(0).textRank()).isEqualTo(20);
    }

    @Test
    void withoutARerankerTheFirstStageOrderStands() {
        HybridRetriever retriever = new HybridRetriever(store(), new HashingEmbeddingClient(384));
        List<Hit> hits = retriever.retrieve("q", null, 3, null, Mode.TEXT);
        assertThat(hits).extracting(h -> h.chunk().chunkId()).containsExactly(1L, 2L, 3L);
        assertThat(hits).extracting(Hit::rerankScore).containsOnlyNulls();
    }
}
