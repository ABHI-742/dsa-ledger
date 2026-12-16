package com.abhi.dsaledger.rag;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.ai.EmbeddingClient;
import com.abhi.dsaledger.ai.Reranker;
import com.abhi.dsaledger.rag.ChunkStore.Ranked;
import com.abhi.dsaledger.rag.ChunkStore.StoredChunk;

/**
 * Retrieval in three modes:
 * <ul>
 *   <li>VECTOR: cosine nearest neighbours from pgvector (HNSW).</li>
 *   <li>TEXT: Postgres full-text search with OR-ed lexemes.</li>
 *   <li>HYBRID: both, each over a candidate pool several times larger than k, merged with Reciprocal Rank
 *       Fusion. Vectors catch paraphrases; full text catches exact identifiers ("LRU", "heapify") that a
 *       small embedding model can blur.</li>
 * </ul>
 * With a {@link Reranker}, the best {@code rerankCandidates} of that list are then read again, question and
 * passage together, by a cross-encoder, and reordered by its score: the first stage finds candidates cheaply,
 * the second decides their order.
 * Not a Spring bean on its own: {@link LectureService} builds one per embedder, so the evaluation can
 * compare embedders without restarting the application.
 */
public class HybridRetriever {

    public enum Mode { VECTOR, TEXT, HYBRID }

    /**
     * @param score      the fused (or single-list) score the hit was ranked by
     * @param similarity cosine similarity to the question, when the vector side found it
     * @param vectorRank 1-based rank in the vector list, or null when it was not in that list
     * @param textRank   1-based rank in the full-text list, or null
     * @param rerankScore the cross-encoder's logit for this passage, or null without a reranker
     */
    public record Hit(StoredChunk chunk, double score, @Nullable Double similarity, @Nullable Integer vectorRank,
                      @Nullable Integer textRank, @Nullable Double rerankScore) {
        /** Both searches found it: the hits hybrid retrieval is most sure of. */
        public boolean inBoth() {
            return vectorRank != null && textRank != null;
        }
    }

    static final int POOL_FACTOR = 5;
    static final int MIN_POOL = 20;

    static final int DEFAULT_RERANK_CANDIDATES = 20;

    private final ChunkStore store;
    private final EmbeddingClient embeddings;
    private final Reranker reranker;
    private final int rerankCandidates;

    public HybridRetriever(ChunkStore store, EmbeddingClient embeddings) {
        this(store, embeddings, Reranker.NONE, DEFAULT_RERANK_CANDIDATES);
    }

    public HybridRetriever(ChunkStore store, EmbeddingClient embeddings, Reranker reranker, int rerankCandidates) {
        this.store = store;
        this.embeddings = embeddings;
        this.reranker = reranker;
        this.rerankCandidates = rerankCandidates;
    }

    /**
     * @param queryVector the question already embedded with this retriever's embedder (null for TEXT)
     * @param lectureIds  restrict to these lectures, or null for all
     */
    public List<Hit> retrieve(String question, float @Nullable [] queryVector, int k,
                              @Nullable Collection<Long> lectureIds, Mode mode) {
        int keep = reranker.enabled() ? Math.max(k, rerankCandidates) : k;
        int pool = Math.max(MIN_POOL, keep * POOL_FACTOR);
        List<Ranked> vector = mode == Mode.TEXT ? List.of()
            : store.vectorRanking(java.util.Objects.requireNonNull(queryVector),
                mode == Mode.VECTOR ? keep : pool, lectureIds, embeddings.name());
        List<Ranked> text = mode == Mode.VECTOR ? List.of()
            : store.textRanking(question, mode == Mode.TEXT ? keep : pool, lectureIds);

        Map<Long, Double> similarity = new HashMap<>();
        vector.forEach(r -> similarity.put(r.chunkId(), r.score()));
        Map<Long, Integer> vectorRank = ranks(vector);
        Map<Long, Integer> textRank = ranks(text);

        List<RankFusion.Fused> ranked = switch (mode) {
            case VECTOR -> vector.stream().map(r -> new RankFusion.Fused(r.chunkId(), r.score())).toList();
            case TEXT -> text.stream().map(r -> new RankFusion.Fused(r.chunkId(), r.score())).toList();
            case HYBRID -> RankFusion.fuse(List.of(ids(vector), ids(text)), RankFusion.DEFAULT_K);
        };
        List<RankFusion.Fused> top = ranked.subList(0, Math.min(keep, ranked.size()));
        Map<Long, StoredChunk> chunks = store.fetch(top.stream().map(RankFusion.Fused::id).toList());
        List<Hit> hits = new ArrayList<>(top.size());
        for (RankFusion.Fused f : top) {
            StoredChunk c = chunks.get(f.id());
            if (c != null) { // deleted between ranking and fetch
                hits.add(new Hit(c, f.score(), similarity.get(f.id()), vectorRank.get(f.id()),
                    textRank.get(f.id()), null));
            }
        }
        if (!reranker.enabled() || hits.isEmpty()) {
            return hits;
        }
        List<Double> scores = reranker.score(question, hits.stream().map(h -> h.chunk().content()).toList());
        List<Hit> reranked = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            Hit h = hits.get(i);
            reranked.add(new Hit(h.chunk(), h.score(), h.similarity(), h.vectorRank(), h.textRank(), scores.get(i)));
        }
        // Stable sort: equal scores keep the first stage's order.
        reranked.sort(Comparator.comparingDouble(Hit::rerankScore).reversed());
        return List.copyOf(reranked.subList(0, Math.min(k, reranked.size())));
    }

    public Reranker reranker() {
        return reranker;
    }

    public EmbeddingClient embeddings() {
        return embeddings;
    }

    private static Map<Long, Integer> ranks(List<Ranked> ranking) {
        Map<Long, Integer> out = new HashMap<>();
        for (int i = 0; i < ranking.size(); i++) {
            out.putIfAbsent(ranking.get(i).chunkId(), i + 1);
        }
        return out;
    }

    private static List<Long> ids(List<Ranked> ranking) {
        return ranking.stream().map(Ranked::chunkId).toList();
    }
}
