package com.abhi.dsaledger.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import com.abhi.dsaledger.ai.EmbeddingClient;
import com.abhi.dsaledger.ai.HashingEmbeddingClient;
import com.abhi.dsaledger.ai.LlmClient;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.jobs.JobQueue;
import com.abhi.dsaledger.rag.HybridRetriever.Hit;
import com.abhi.dsaledger.rag.TranscriptChunker.Chunk;
import com.abhi.dsaledger.web.ApiException;
import com.abhi.dsaledger.web.WebUrls;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lecture Q&amp;A. Ingest is split in two: {@link #submit} validates and stores the transcript, and
 * {@link #process} (run by a background job) parses, chunks, embeds and indexes it. Questions go through
 * {@link HybridRetriever}; the configured LLM then answers with [S#] citations, or without an LLM the
 * best-matching sentences are quoted.
 */
@Service
public class LectureService {

    public record Source(int n, long lectureId, String title, int startSeconds, String timestamp, String link,
                         double score, Double similarity, String excerpt) {
    }

    public record Answer(String answer, String mode, String retrieval, String provider, List<Source> sources) {
    }

    public record Processed(long lectureId, int cues, int chunks, String embedding) {
    }

    static final int COLUMN_DIMENSIONS = 384;
    private static final String SYSTEM_PROMPT = """
        You answer questions about data-structures-and-algorithms lectures.
        Use only the numbered transcript excerpts you are given. Cite them inline as [S1], [S2].
        If the excerpts do not contain the answer, say that the lectures do not cover it. Be concise.""";

    private static final Logger log = LoggerFactory.getLogger(LectureService.class);

    private final LectureRepository lectures;
    private final ChunkStore chunks;
    private final EmbeddingClient embeddings;
    private final HybridRetriever retriever;
    private final LlmClient llm;
    private final TranscriptChunker chunker;
    private final MeterRegistry meters;
    private final int defaultTopK;
    private final HybridRetriever.Mode mode;
    private final TransactionTemplate tx;
    private final JobQueue jobs;
    private final int maxAttempts;

    public LectureService(LectureRepository lectures, ChunkStore chunks, EmbeddingClient embeddings, LlmClient llm,
                          DsaLedgerProperties props, MeterRegistry meters, TransactionTemplate tx, JobQueue jobs) {
        if (embeddings.dimensions() != COLUMN_DIMENSIONS) {
            throw new IllegalStateException("embedding dimensions must be " + COLUMN_DIMENSIONS
                + " to match lecture_chunk.embedding, got " + embeddings.dimensions());
        }
        this.lectures = lectures;
        this.chunks = chunks;
        this.embeddings = embeddings;
        this.retriever = new HybridRetriever(chunks, embeddings);
        this.llm = llm;
        this.chunker = new TranscriptChunker(props.rag().chunkTargetChars(), props.rag().chunkOverlapChars());
        this.meters = meters;
        this.defaultTopK = props.rag().topK();
        this.mode = HybridRetriever.Mode.valueOf(props.rag().retrieval().toUpperCase(Locale.ROOT));
        this.tx = tx;
        this.jobs = jobs;
        this.maxAttempts = props.jobs().maxAttempts();
    }

    public record Submitted(long lectureId, long jobId, String status) {
    }

    /**
     * Validates the transcript up front (so bad input is a 400, not a failed job), then stores the lecture,
     * its transcript and its indexing job in one transaction: there is never a lecture without a job to
     * index it, nor a job pointing at a lecture that was rolled back.
     */
    public Submitted submit(String title, String videoUrl, Set<String> topics, String transcript) {
        if (TranscriptParser.parse(transcript).isEmpty()) {
            throw ApiException.badRequest("transcript has no text");
        }
        return tx.execute(s -> {
            Lecture saved = lectures.save(new Lecture(title, videoUrl, topics));
            chunks.saveTranscript(saved.getId(), transcript);
            long jobId = enqueueIndex(saved.getId());
            return new Submitted(saved.getId(), jobId, saved.getStatus().name());
        });
    }

    /**
     * Queues re-indexing for every lecture embedded with a different model than the current one (after
     * switching EMBEDDING_PROVIDER). Lectures stay READY and answer from their old chunks until the swap.
     */
    public record Reindex(String embeddingModel, List<Long> queued, List<Long> skippedNoTranscript) {
    }

    public Reindex reindexStale() {
        List<Long> queued = new ArrayList<>();
        List<Long> skipped = new ArrayList<>();
        for (Lecture l : lectures.findAll()) {
            if (embeddings.name().equals(l.getEmbeddingModel())) {
                continue;
            }
            // Lectures added before transcripts were stored cannot be rebuilt; they keep their old chunks.
            if (chunks.hasTranscript(l.getId())) {
                enqueueIndex(l.getId());
                queued.add(l.getId());
            } else {
                skipped.add(l.getId());
            }
        }
        return new Reindex(embeddings.name(), queued, skipped);
    }

    private long enqueueIndex(long lectureId) {
        return jobs.enqueue(LectureIndexJob.TYPE, Map.of("lectureId", lectureId), null,
            LectureIndexJob.TYPE + ":" + lectureId, maxAttempts);
    }

    /**
     * (Re)builds a lecture's chunks with the current embedder. Embedding happens outside a transaction;
     * the old chunks are swapped for the new ones atomically, so questions never see a half-indexed lecture.
     */
    public Processed process(long lectureId) {
        String transcript = chunks.loadTranscript(lectureId).orElseThrow(() -> lectures.existsById(lectureId)
            ? ApiException.badRequest("lecture " + lectureId + " has no stored transcript; add it again to re-index")
            : ApiException.notFound("lecture"));
        List<TranscriptParser.Cue> cues = TranscriptParser.parse(transcript);
        List<Chunk> parts = chunker.chunk(cues);
        List<float[]> vectors = embeddings.embed(parts.stream().map(Chunk::text).toList());
        tx.executeWithoutResult(s -> {
            Lecture l = lectures.findById(lectureId).orElseThrow(() -> ApiException.notFound("lecture"));
            chunks.deleteForLecture(lectureId);
            chunks.insertAll(lectureId, parts, vectors);
            l.markReady(embeddings.name());
        });
        meters.counter("dsaledger.rag.chunks_ingested").increment(parts.size());
        log.info("Indexed lecture {}: {} cues, {} chunks with {}", lectureId, cues.size(), parts.size(),
            embeddings.name());
        return new Processed(lectureId, cues.size(), parts.size(), embeddings.name());
    }

    /** Called when indexing is given up on. A lecture that already has chunks keeps serving them. */
    public void markFailed(long lectureId, String error) {
        tx.executeWithoutResult(s -> lectures.findById(lectureId).ifPresent(l -> {
            if (chunks.countForLecture(lectureId) > 0) {
                l.recordReindexError(error);
            } else {
                l.markFailed(error);
            }
        }));
    }

    public Answer ask(String question, Long lectureId, Integer topK) {
        if (lectureId != null && !lectures.existsById(lectureId)) {
            throw ApiException.notFound("lecture");
        }
        if (HashingEmbeddingClient.tokens(question).isEmpty()) {
            throw ApiException.badRequest("question has no searchable words");
        }
        int k = topK == null ? defaultTopK : topK;
        Timer.Sample sample = Timer.start(meters);
        float[] q = mode == HybridRetriever.Mode.TEXT ? null : embeddings.embed(List.of(question)).get(0);
        List<Hit> hits = retriever.retrieve(question, q, k, lectureId == null ? null : List.of(lectureId), mode);
        List<Source> sources = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            ChunkStore.StoredChunk c = hits.get(i).chunk();
            Double sim = hits.get(i).similarity();
            sources.add(new Source(i + 1, c.lectureId(), c.title(), c.startSeconds(),
                TranscriptParser.formatTimestamp(c.startSeconds()), link(c.videoUrl(), c.startSeconds()),
                round(hits.get(i).score(), 4), sim == null ? null : round(sim, 3), c.content()));
        }

        String retrieval = mode.name().toLowerCase(Locale.ROOT);
        Answer answer;
        if (hits.isEmpty()) {
            answer = new Answer("No indexed lecture passage matches this question.", "empty", retrieval, llm.name(),
                List.of());
        } else if (llm.enabled()) {
            answer = new Answer(llm.complete(SYSTEM_PROMPT, prompt(question, sources)), "generated", retrieval,
                llm.name(), sources);
        } else {
            answer = new Answer(extractive(question, sources), "extractive", retrieval, llm.name(), sources);
        }
        sample.stop(meters.timer("dsaledger.rag.ask", "mode", answer.mode()));
        return answer;
    }

    public String embeddingModel() {
        return embeddings.name();
    }

    private static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }

    static String prompt(String question, List<Source> sources) {
        String context = sources.stream()
            .map(s -> "[S%d | %s | %s]\n%s".formatted(s.n(), s.title(), s.timestamp(), s.excerpt()))
            .collect(Collectors.joining("\n\n"));
        return "Transcript excerpts:\n\n" + context + "\n\nQuestion: " + question;
    }

    /**
     * Without an LLM: pick the (up to) three sentences across the retrieved chunks that share the most
     * words with the question, keep them in source order, and cite where each came from.
     */
    static String extractive(String question, List<Source> sources) {
        Set<String> qWords = words(question);
        record Scored(int source, int order, String sentence, double score) {
        }
        List<Scored> scored = new ArrayList<>();
        int order = 0;
        for (Source s : sources) {
            for (String sentence : s.excerpt().split("(?<=[.?!])\\s+")) {
                Set<String> w = words(sentence);
                if (w.isEmpty()) {
                    continue;
                }
                long overlap = w.stream().filter(qWords::contains).count();
                // Earlier (better-ranked) sources win ties.
                scored.add(new Scored(s.n(), order++, sentence.trim(), overlap - s.n() * 0.01));
            }
        }
        // Overlapping chunks repeat sentences; keep each sentence once.
        Set<String> seen = new HashSet<>();
        List<Scored> best = scored.stream()
            .sorted(Comparator.comparingDouble(Scored::score).reversed())
            .filter(s -> seen.add(s.sentence()))
            .limit(3)
            .sorted(Comparator.comparingInt(Scored::order))
            .toList();
        String body = best.stream().map(b -> b.sentence() + " [S" + b.source() + "]")
            .collect(Collectors.joining(" "));
        return "No language model is configured, so this answer is quoted from the closest transcript passages: "
            + body;
    }

    private static Set<String> words(String text) {
        Set<String> out = new HashSet<>();
        for (String t : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (t.length() > 2) {
                out.add(t);
            }
        }
        return out;
    }

    /** A deep link to the moment in the video; null without a URL, or for one that is not http(s). */
    static String link(String videoUrl, int seconds) {
        if (!WebUrls.isSafe(videoUrl)) {
            return null;
        }
        if (videoUrl.contains("youtube.com/watch") || videoUrl.contains("youtu.be/")) {
            return videoUrl + (videoUrl.contains("?") ? "&" : "?") + "t=" + seconds + "s";
        }
        return videoUrl + "#t=" + seconds;
    }
}
