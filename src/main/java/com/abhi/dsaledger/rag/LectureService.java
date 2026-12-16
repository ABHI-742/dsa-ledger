package com.abhi.dsaledger.rag;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import com.abhi.dsaledger.ai.Chat;
import com.abhi.dsaledger.ai.EmbeddingClient;
import com.abhi.dsaledger.ai.HashingEmbeddingClient;
import com.abhi.dsaledger.ai.LlmClient;
import com.abhi.dsaledger.ai.Reranker;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.jobs.JobQueue;
import com.abhi.dsaledger.rag.HybridRetriever.Hit;
import com.abhi.dsaledger.rag.TranscriptChunker.Chunk;
import com.abhi.dsaledger.web.ApiException;
import com.abhi.dsaledger.web.WebUrls;
import tools.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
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

    /**
     * One retrieved passage. {@code vectorRank} and {@code textRank} are its places in the two searches (null
     * where a search did not find it), so a client can see why it ranked where it did; {@code rerankScore} is
     * the cross-encoder's logit, when a reranker ordered the passages.
     */
    public record Source(int n, long lectureId, String title, int startSeconds, String timestamp,
                         @Nullable String link,
                         double score, @Nullable Double similarity, @Nullable Integer vectorRank,
                         @Nullable Integer textRank, @Nullable Double rerankScore,
                         String excerpt) {
    }

    /** One tool the assistant ran: what it asked for, whether it worked, and how long it took. */
    public record ToolStep(String tool, JsonNode input, String outcome, long millis) {
    }

    /**
     * @param mode      generated (one LLM call), agent (LLM with tools), extractive (no LLM) or empty
     * @param toolCalls the tools the assistant ran, in order (agent mode only)
     * @param cached    served from the answer cache
     * @param fallback  why the answer is quoted although an LLM is configured: llm_error, time_budget or
     *                  truncated (the model ran out of tokens in the middle of a tool call); null otherwise
     * @param truncated the model hit its output limit, so the answer may stop mid-sentence
     * @param confidence how likely the best passage is to answer the question ({@link Confidence})
     * @param citations  whether the answer's [S#] citations exist (generated, agent and extractive answers)
     * @param groundedness how much of a generated answer the passages support (generated and agent answers)
     */
    public record Answer(String answer, String mode, String retrieval, String provider, List<Source> sources,
                         List<ToolStep> toolCalls, boolean cached, @Nullable String fallback, boolean truncated,
                         @Nullable Confidence confidence, @Nullable Citations citations,
                         Groundedness.@Nullable Result groundedness) {
        public Answer(String answer, String mode, String retrieval, String provider, List<Source> sources) {
            this(answer, mode, retrieval, provider, sources, List.of(), false, null, false);
        }

        public Answer(String answer, String mode, String retrieval, String provider, List<Source> sources,
                      List<ToolStep> toolCalls, boolean cached, @Nullable String fallback, boolean truncated) {
            this(answer, mode, retrieval, provider, sources, toolCalls, cached, fallback, truncated, null, null, null);
        }

        Answer asCached() {
            return new Answer(answer, mode, retrieval, provider, sources, toolCalls, true, fallback, truncated,
                confidence, citations, groundedness);
        }

        public Answer withToolCalls(List<ToolStep> steps) {
            return new Answer(answer, mode, retrieval, provider, sources, List.copyOf(steps), cached, fallback,
                truncated, confidence, citations, groundedness);
        }

        Answer withChecks(Confidence confidence, @Nullable Citations citations,
                          Groundedness.@Nullable Result groundedness) {
            return new Answer(answer, mode, retrieval, provider, sources, toolCalls, cached, fallback, truncated,
                confidence, citations, groundedness);
        }

        /** Only complete answers that the model (or the extractive path, by design) produced may be cached. */
        public boolean cacheable() {
            return fallback == null && !truncated;
        }
    }

    /** @param reused chunks whose text was already embedded with this model, so their vectors were reused */
    public record Processed(long lectureId, int cues, int chunks, int reused, String embedding) {
    }

    static final int COLUMN_DIMENSIONS = 384;
    /**
     * Part of every answer-cache key: bump it when SYSTEM_PROMPT, the prompt layout or the shape of a cached
     * answer changes. 2: answers carry confidence, citations and groundedness.
     */
    static final String PROMPT_VERSION = "2";

    /**
     * A claim is supported when this share of its content words appears in the passages, and its best passage
     * match reaches this embedding similarity. Set on the labelled answers in AnswerFaithfulnessEvalTest:
     * coverage carries the decision (invented claims reached at most 0.44 there, faithful ones at least 0.75);
     * similarity only rules out claims on another subject, since faithful paraphrases scored as low as 0.40.
     */
    public static final double GROUNDED_COVERAGE = 0.6;
    public static final double GROUNDED_SIMILARITY = 0.35;
    /** An answer with less of its claims supported is counted as dsaledger.rag.ungrounded_answers. */
    public static final double GROUNDED_FLAG_BELOW = 0.5;

    /** The groundedness judge with the application's thresholds (see AnswerFaithfulnessEvalTest). */
    public static Groundedness groundedness(EmbeddingClient embeddings) {
        return new Groundedness(embeddings, GROUNDED_SIMILARITY, GROUNDED_COVERAGE);
    }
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
    private final RagCache cache;
    private final ObservationRegistry observations;
    private final double minConfidence;
    private final @Nullable Groundedness groundedness;

    public LectureService(LectureRepository lectures, ChunkStore chunks, EmbeddingClient embeddings, LlmClient llm,
                          Reranker reranker, DsaLedgerProperties props, MeterRegistry meters, TransactionTemplate tx,
                          JobQueue jobs, RagCache cache, ObservationRegistry observations) {
        if (embeddings.dimensions() != COLUMN_DIMENSIONS) {
            throw new IllegalStateException("embedding dimensions must be " + COLUMN_DIMENSIONS
                + " to match lecture_chunk.embedding, got " + embeddings.dimensions());
        }
        this.lectures = lectures;
        this.chunks = chunks;
        this.embeddings = embeddings;
        this.retriever = new HybridRetriever(chunks, embeddings, reranker, props.rag().rerankCandidates());
        this.llm = llm;
        this.chunker = new TranscriptChunker(props.rag().chunkTargetChars(), props.rag().chunkOverlapChars());
        this.meters = meters;
        this.defaultTopK = props.rag().topK();
        this.mode = HybridRetriever.Mode.valueOf(props.rag().retrieval().toUpperCase(Locale.ROOT));
        this.tx = tx;
        this.jobs = jobs;
        this.maxAttempts = props.jobs().maxAttempts();
        this.cache = cache;
        this.observations = observations;
        this.minConfidence = props.rag().minConfidence();
        this.groundedness = props.rag().groundedness() ? groundedness(embeddings) : null;
    }

    public record Submitted(long lectureId, long jobId, String status) {
    }

    /**
     * Validates the transcript up front (so bad input is a 400, not a failed job), then stores the lecture,
     * its transcript and its indexing job in one transaction: there is never a lecture without a job to
     * index it, nor a job pointing at a lecture that was rolled back.
     */
    public Submitted submit(String title, String videoUrl, Set<String> topics, String transcript) {
        return submit(title, videoUrl, topics, transcript, null);
    }

    /** {@code requestedBy}: the staff member told when indexing finishes or fails (null: no one). */
    public Submitted submit(String title, String videoUrl, Set<String> topics, String transcript,
                            @Nullable Long requestedBy) {
        if (TranscriptParser.parse(transcript).isEmpty()) {
            throw ApiException.badRequest("transcript has no text");
        }
        return tx.execute(s -> {
            Lecture saved = lectures.save(new Lecture(title, videoUrl, topics));
            chunks.saveTranscript(saved.getId(), transcript);
            long jobId = enqueueIndex(saved.getId(), requestedBy, false);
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
        return reindexStale(null);
    }

    /** {@code requestedBy} is told about lectures that fail to re-index (not about each one that succeeds). */
    public Reindex reindexStale(@Nullable Long requestedBy) {
        List<Long> queued = new ArrayList<>();
        List<Long> skipped = new ArrayList<>();
        for (Lecture l : lectures.findAll()) {
            if (embeddings.name().equals(l.getEmbeddingModel())) {
                continue;
            }
            // Lectures added before transcripts were stored cannot be rebuilt; they keep their old chunks.
            if (chunks.hasTranscript(l.getId())) {
                enqueueIndex(l.getId(), requestedBy, true);
                queued.add(l.getId());
            } else {
                skipped.add(l.getId());
            }
        }
        return new Reindex(embeddings.name(), queued, skipped);
    }

    private long enqueueIndex(long lectureId, @Nullable Long requestedBy, boolean reindex) {
        Map<String, Object> payload = new java.util.HashMap<>(Map.of("lectureId", lectureId, "reindex", reindex));
        if (requestedBy != null) {
            payload.put("requestedBy", requestedBy);
        }
        return jobs.enqueue(LectureIndexJob.TYPE, payload, requestedBy,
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
        List<TranscriptParser.Cue> cues = stage("parse", () -> TranscriptParser.parse(transcript));
        List<Chunk> parts = stage("chunk", () -> chunker.chunk(cues));
        float[][] vectors = new float[parts.size()][];
        int reused = stage("embed", () -> embedReusing(parts, vectors));
        stage("store", () -> {
            tx.executeWithoutResult(s -> {
                Lecture l = lectures.findById(lectureId).orElseThrow(() -> ApiException.notFound("lecture"));
                chunks.deleteForLecture(lectureId);
                chunks.insertAll(lectureId, parts, java.util.Arrays.asList(vectors));
                l.markReady(embeddings.name());
                chunks.bumpIndexVersion(); // same transaction: cached answers can never outlive these chunks
            });
            return null;
        });
        meters.counter("dsaledger.rag.chunks_ingested").increment(parts.size());
        meters.counter("dsaledger.rag.chunks_reused").increment(reused);
        meters.summary("dsaledger.rag.chunks_per_lecture").record(parts.size());
        log.info("Indexed lecture {}: {} cues, {} chunks ({} reused) with {}", lectureId, cues.size(), parts.size(),
            reused, embeddings.name());
        return new Processed(lectureId, cues.size(), parts.size(), reused, embeddings.name());
    }

    /**
     * Fills {@code out} with a vector per chunk: reused when a chunk with the same text was already embedded by
     * this model (in this or any lecture), embedded otherwise. Returns how many were reused.
     */
    private int embedReusing(List<Chunk> parts, float[][] out) {
        List<String> hashes = parts.stream().map(c -> ChunkStore.sha256(c.text())).toList();
        Map<String, float[]> known = chunks.embeddedByHash(hashes, embeddings.name());
        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            float[] v = known.get(hashes.get(i));
            if (v != null && v.length == embeddings.dimensions()) {
                out[i] = v;
            } else {
                missing.add(i);
            }
        }
        if (!missing.isEmpty()) {
            List<float[]> fresh = embeddings.embed(missing.stream().map(i -> parts.get(i).text()).toList());
            for (int j = 0; j < missing.size(); j++) {
                out[missing.get(j)] = fresh.get(j);
            }
        }
        return parts.size() - missing.size();
    }

    /** Times one indexing stage: dsaledger.rag.index.stage{stage}. */
    private <T> T stage(String name, java.util.function.Supplier<T> work) {
        return meters.timer("dsaledger.rag.index.stage", "stage", name).record(work);
    }

    /** Deletes a lecture with its chunks, and drops cached answers that may have quoted it. */
    public void delete(long lectureId) {
        if (!lectures.existsById(lectureId)) {
            throw ApiException.notFound("lecture");
        }
        tx.executeWithoutResult(s -> {
            lectures.deleteById(lectureId);
            chunks.bumpIndexVersion();
        });
    }

    /** Called when indexing is given up on. A lecture that already has chunks keeps serving them. */
    public void markFailed(long lectureId, @Nullable String error) {
        tx.executeWithoutResult(s -> lectures.findById(lectureId).ifPresent(l -> {
            if (chunks.countForLecture(lectureId) > 0) {
                l.recordReindexError(error);
            } else {
                l.markFailed(error);
            }
        }));
    }

    /**
     * One-shot question answering: retrieve, then one LLM call (or the extractive answer without an LLM, or when
     * the LLM fails). Answers are cached until the index changes; fallback answers are not.
     */
    public Answer ask(String question, Long lectureId, Integer topK) {
        int k = checkQuestion(question, lectureId, topK);
        Timer.Sample sample = Timer.start(meters);
        Optional<String> key = cache.answerKey("oneshot", PROMPT_VERSION, normalisedQuestion(question),
            String.valueOf(lectureId), String.valueOf(k), retrievalMode(), embeddings.name(), llm.name(),
            retriever.reranker().name(), String.valueOf(minConfidence));
        Optional<Answer> hit = key.flatMap(cache::findAnswer);
        if (hit.isPresent()) {
            sample.stop(meters.timer("dsaledger.rag.ask", "mode", hit.get().mode(), "cached", "true"));
            return hit.get();
        }
        List<Source> sources = search(question, lectureId, k);
        Answer answer;
        if (sources.isEmpty()) {
            answer = new Answer(NO_MATCH, "empty", retrievalMode(), llm.name(), List.of());
        } else if (Confidence.ofSources(sources).belowThreshold(minConfidence)) {
            // The reranker judged even the best passage irrelevant: say so instead of asking the LLM to try.
            meters.counter("dsaledger.rag.refusals").increment();
            answer = check(new Answer(NOT_COVERED, "not_covered", retrievalMode(), llm.name(), sources));
        } else if (llm.enabled()) {
            answer = check(generate(question, sources));
        } else {
            answer = check(new Answer(extractive(question, sources), "extractive", retrievalMode(), llm.name(),
                sources));
        }
        if (answer.cacheable()) {
            key.ifPresent(kk -> cache.storeAnswer(kk, answer));
        }
        sample.stop(meters.timer("dsaledger.rag.ask", "mode", answer.mode(), "cached", "false"));
        return answer;
    }

    /**
     * Answers without the model, for a caller who may not use it now (the daily budget is spent): a cached model
     * answer if there is one (it costs nothing), else the extractive answer marked with {@code reason}.
     */
    public Answer askWithoutModel(String question, Long lectureId, Integer topK, String reason) {
        int k = checkQuestion(question, lectureId, topK);
        Optional<Answer> hit = cache.answerKey("oneshot", PROMPT_VERSION, normalisedQuestion(question),
                String.valueOf(lectureId), String.valueOf(k), retrievalMode(), embeddings.name(), llm.name(),
                retriever.reranker().name(), String.valueOf(minConfidence))
            .flatMap(cache::findAnswer);
        if (hit.isPresent()) {
            return hit.get();
        }
        List<Source> sources = search(question, lectureId, k);
        if (sources.isEmpty()) {
            return new Answer(NO_MATCH, "empty", retrievalMode(), llm.name(), List.of());
        }
        meters.counter("dsaledger.rag.llm_fallbacks", "reason", reason).increment();
        return check(new Answer(extractive(question, sources), "extractive", retrievalMode(), llm.name(), sources,
            List.of(), false, reason, false));
    }

    static final String NO_MATCH = "No indexed lecture passage matches this question.";
    static final String NOT_COVERED = "The lectures do not seem to cover this: the closest passages found are listed, "
        + "but none of them looks like an answer.";

    /**
     * Adds the answer checks: confidence always; citations for answers that cite; groundedness for answers a
     * model wrote. Each is also recorded: dsaledger.rag.confidence{basis}, dsaledger.rag.citations{outcome},
     * dsaledger.rag.groundedness and dsaledger.rag.ungrounded_answers.
     */
    public Answer check(Answer answer) {
        Confidence confidence = Confidence.ofSources(answer.sources());
        if (confidence.score() != null) {
            meters.summary("dsaledger.rag.confidence", "basis", confidence.basis()).record(confidence.score());
        }
        boolean written = "generated".equals(answer.mode()) || "agent".equals(answer.mode());
        Citations citations = null;
        if (written || "extractive".equals(answer.mode())) {
            citations = Citations.check(answer.answer(), answer.sources());
            meters.counter("dsaledger.rag.citations", "outcome", citations.outcome()).increment();
        }
        Groundedness.Result grounded = null;
        if (written && groundedness != null && !answer.sources().isEmpty()) {
            try {
                grounded = groundedness.score(answer.answer(),
                    answer.sources().stream().map(Source::excerpt).toList());
            } catch (RuntimeException e) {
                // A judge that fails must not fail the answer it judges.
                log.warn("Groundedness check failed: {}", e.toString());
            }
            if (grounded != null && grounded.score() != null) {
                meters.summary("dsaledger.rag.groundedness").record(grounded.score());
                if (grounded.score() < GROUNDED_FLAG_BELOW) {
                    meters.counter("dsaledger.rag.ungrounded_answers").increment();
                }
            }
        }
        return answer.withChecks(confidence, citations, grounded);
    }

    private Answer generate(String question, List<Source> sources) {
        Chat.Reply reply;
        try {
            reply = llm.chat(new Chat.Request(SYSTEM_PROMPT,
                List.of(new Chat.UserText(prompt(question, sources))), List.of(), false));
        } catch (RuntimeException e) {
            return fallback(question, sources, "llm_error", e.toString());
        }
        boolean truncated = isTruncated(reply);
        return new Answer(reply.text(), "generated", retrievalMode(), llm.name(), sources, List.of(), false, null,
            truncated);
    }

    /** True when the model stopped at its output limit; counted as dsaledger.rag.truncated_answers. */
    public boolean isTruncated(Chat.Reply reply) {
        boolean truncated = "max_tokens".equals(reply.stopReason());
        if (truncated) {
            meters.counter("dsaledger.rag.truncated_answers").increment();
        }
        return truncated;
    }

    /**
     * The extractive answer, marked with why the configured LLM was not used: llm_error (failure or open
     * circuit), time_budget or truncated. Counted as dsaledger.rag.llm_fallbacks{reason}.
     */
    public Answer fallback(String question, List<Source> sources, String reason, @Nullable String detail) {
        log.warn("Answering extractively ({}): {}", reason, detail);
        meters.counter("dsaledger.rag.llm_fallbacks", "reason", reason).increment();
        String text = sources.isEmpty() ? NO_MATCH : extractive(question, sources);
        return check(new Answer(text, sources.isEmpty() ? "empty" : "extractive", retrievalMode(), llm.name(),
            sources, List.of(), false, reason, false));
    }

    /** Validates a question and returns the k to use. */
    public int checkQuestion(String question, @Nullable Long lectureId, @Nullable Integer topK) {
        if (lectureId != null && !lectures.existsById(lectureId)) {
            throw ApiException.notFound("lecture");
        }
        if (HashingEmbeddingClient.tokens(question).isEmpty()) {
            throw ApiException.badRequest("question has no searchable words");
        }
        return topK == null ? defaultTopK : topK;
    }

    /**
     * Retrieves the k best passages, numbered from 1. Recorded as the observation dsaledger.rag.retrieve, with
     * ranking metrics: dsaledger.rag.retrievals{mode, outcome}, dsaledger.rag.top_similarity (best cosine
     * similarity among the hits) and dsaledger.rag.agreement (share of hits both searches found; hybrid only).
     */
    public List<Source> search(String query, @Nullable Long lectureId, int k) {
        return Observation.createNotStarted("dsaledger.rag.retrieve", observations)
            .contextualName("rag retrieve")
            .lowCardinalityKeyValue("mode", retrievalMode())
            .observe(() -> {
                float[] q = mode == HybridRetriever.Mode.TEXT ? null
                    : cache.queryVector(embeddings.name(), query, () -> embeddings.embed(List.of(query)).get(0));
                List<Hit> hits = retriever.retrieve(query, q, k, lectureId == null ? null : List.of(lectureId), mode);
                recordRanking(hits);
                List<Source> sources = new ArrayList<>();
                for (int i = 0; i < hits.size(); i++) {
                    Hit h = hits.get(i);
                    ChunkStore.StoredChunk c = h.chunk();
                    sources.add(new Source(i + 1, c.lectureId(), c.title(), c.startSeconds(),
                        TranscriptParser.formatTimestamp(c.startSeconds()), link(c.videoUrl(), c.startSeconds()),
                        round(h.score(), 4), h.similarity() == null ? null : round(h.similarity(), 3),
                        h.vectorRank(), h.textRank(), h.rerankScore() == null ? null : round(h.rerankScore(), 3),
                        c.content()));
                }
                return sources;
            });
    }

    private void recordRanking(List<Hit> hits) {
        String m = retrievalMode();
        meters.counter("dsaledger.rag.retrievals", "mode", m, "outcome", hits.isEmpty() ? "empty" : "hits")
            .increment();
        hits.stream().map(Hit::similarity).filter(java.util.Objects::nonNull).max(Double::compare)
            .ifPresent(best -> meters.summary("dsaledger.rag.top_similarity", "mode", m).record(best));
        if (mode == HybridRetriever.Mode.HYBRID && !hits.isEmpty()) {
            meters.summary("dsaledger.rag.agreement").record(
                (double) hits.stream().filter(Hit::inBoth).count() / hits.size());
        }
    }

    public String retrievalMode() {
        return mode.name().toLowerCase(Locale.ROOT);
    }

    public static String normalisedQuestion(String question) {
        return RagCache.normalise(question);
    }

    public LlmClient llm() {
        return llm;
    }

    public String embeddingModel() {
        return embeddings.name();
    }

    public String rerankerName() {
        return retriever.reranker().name();
    }

    private static double round(double v, int places) {
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }

    public static String prompt(String question, List<Source> sources) {
        String context = sources.stream()
            .map(s -> "[S%d | %s | %s]\n%s".formatted(s.n(), s.title(), s.timestamp(), s.excerpt()))
            .collect(Collectors.joining("\n\n"));
        return "Transcript excerpts:\n\n" + context + "\n\nQuestion: " + question;
    }

    /**
     * Without an LLM: pick the (up to) three sentences across the retrieved chunks that share the most
     * words with the question, keep them in source order, and cite where each came from.
     */
    public static String extractive(String question, List<Source> sources) {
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
    static @Nullable String link(@Nullable String videoUrl, int seconds) {
        if (!WebUrls.isSafe(videoUrl)) {
            return null;
        }
        if (videoUrl.contains("youtube.com/watch") || videoUrl.contains("youtu.be/")) {
            return videoUrl + (videoUrl.contains("?") ? "&" : "?") + "t=" + seconds + "s";
        }
        return videoUrl + "#t=" + seconds;
    }
}
