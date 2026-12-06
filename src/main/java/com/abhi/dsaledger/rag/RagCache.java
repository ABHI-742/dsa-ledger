package com.abhi.dsaledger.rag;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Redis caches in front of question answering. Every cache is optional: if Redis fails the work is simply done,
 * and {@code dsaledger.rag.cache{cache, result}} counts hits, misses and errors.
 *
 * <ul>
 *   <li><b>Question embeddings</b>, keyed by embedding model and normalised question. Saves the embedding call
 *       (an HTTP call with the openai provider, ~10 ms of CPU with onnx) for repeated questions.</li>
 *   <li><b>Answers</b>, keyed by the index version and everything the answer depends on. The index version is a
 *       counter bumped whenever a lecture's chunks change or a lecture is deleted, so a cached answer never
 *       outlives the passages it was built from. The caller decides what may be cached: answers built from the
 *       asker's own data (their progress) and fallback answers are not.</li>
 * </ul>
 * Keys hold SHA-256 hashes, never question text.
 */
@Component
public class RagCache {

    static final String VERSION_KEY = "rag:index-version";

    private static final Logger log = LoggerFactory.getLogger(RagCache.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry meters;
    private final ObjectMapper json;
    private final boolean enabled;
    private final Duration queryTtl;
    private final Duration answerTtl;

    public RagCache(StringRedisTemplate redis, MeterRegistry meters, ObjectMapper json, DsaLedgerProperties props) {
        this.redis = redis;
        this.meters = meters;
        this.json = json;
        this.enabled = props.ragCache().enabled();
        this.queryTtl = props.ragCache().queryEmbeddingTtl();
        this.answerTtl = props.ragCache().answerTtl();
    }

    /** The question's embedding from the cache, or computed (and stored) on a miss. */
    public float[] queryVector(String model, String question, Supplier<float[]> compute) {
        if (!enabled || queryTtl.isZero()) {
            return compute.get();
        }
        String key = "rag:qemb:" + hash(model, normalise(question));
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null) {
                count("query_embedding", "hit");
                return decode(cached);
            }
        } catch (RuntimeException e) {
            return failed("query_embedding", e, compute);
        }
        count("query_embedding", "miss");
        float[] v = compute.get();
        try {
            redis.opsForValue().set(key, encode(v), queryTtl);
        } catch (RuntimeException e) {
            log.debug("Could not cache a question embedding: {}", e.getMessage());
        }
        return v;
    }

    /**
     * The key for an answer, or empty when answers are not cached (off, or the index version is unreadable).
     * {@code parts} must name everything the answer depends on besides the index.
     */
    public Optional<String> answerKey(String... parts) {
        if (!enabled || answerTtl.isZero()) {
            return Optional.empty();
        }
        try {
            String version = redis.opsForValue().get(VERSION_KEY);
            String[] all = new String[parts.length + 1];
            all[0] = version == null ? "0" : version;
            System.arraycopy(parts, 0, all, 1, parts.length);
            return Optional.of("rag:answer:" + hash(all));
        } catch (RuntimeException e) {
            count("answer", "error");
            log.debug("Answer cache unavailable: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<LectureService.Answer> findAnswer(String key) {
        try {
            String cached = redis.opsForValue().get(key);
            count("answer", cached == null ? "miss" : "hit");
            return cached == null ? Optional.empty()
                : Optional.of(json.readValue(cached, LectureService.Answer.class).asCached());
        } catch (Exception e) {
            count("answer", "error");
            log.debug("Answer cache read failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public void storeAnswer(String key, LectureService.Answer answer) {
        try {
            redis.opsForValue().set(key, json.writeValueAsString(answer), answerTtl);
        } catch (Exception e) {
            log.debug("Answer cache write failed: {}", e.getMessage());
        }
    }

    /** Makes every cached answer unreachable; call after lecture chunks change. Old entries expire on their own. */
    public void invalidateAnswers() {
        try {
            redis.opsForValue().increment(VERSION_KEY);
        } catch (RuntimeException e) {
            // Redis is down, so nothing can be read from the cache either; answers expire within answerTtl.
            count("answer", "error");
            log.warn("Could not invalidate cached answers: {}", e.getMessage());
        }
    }

    static String normalise(String question) {
        return question.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private float[] failed(String cache, RuntimeException e, Supplier<float[]> compute) {
        count(cache, "error");
        log.debug("{} cache unavailable: {}", cache, e.getMessage());
        return compute.get();
    }

    private void count(String cache, String result) {
        meters.counter("dsaledger.rag.cache", "cache", cache, "result", result).increment();
    }

    static String hash(String... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (String p : parts) {
                md.update(String.valueOf(p).getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0); // separator, so ("ab","c") and ("a","bc") differ
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String encode(float[] v) {
        ByteBuffer b = ByteBuffer.allocate(v.length * Float.BYTES);
        for (float f : v) {
            b.putFloat(f);
        }
        return Base64.getEncoder().encodeToString(b.array());
    }

    static float[] decode(String s) {
        ByteBuffer b = ByteBuffer.wrap(Base64.getDecoder().decode(s));
        float[] v = new float[b.remaining() / Float.BYTES];
        for (int i = 0; i < v.length; i++) {
            v[i] = b.getFloat();
        }
        return v;
    }
}
