package com.abhi.dsaledger.ai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.abhi.dsaledger.ai.WordPieceTokenizer.PairEncoding;
import org.springframework.beans.factory.DisposableBean;

/**
 * Reranker on a local ONNX cross-encoder (cross-encoder/ms-marco-MiniLM-L6-v2 by default: ~90 MB, CPU only,
 * no network at runtime). The question and the passage go through the encoder together as one sentence pair,
 * so every question word can attend to every passage word; the model's single output logit is the relevance
 * score. That joint reading is what a bi-encoder (one vector per text, compared afterwards) cannot do.
 */
public class OnnxCrossEncoder implements Reranker, DisposableBean {

    private static final int BATCH = 16;

    private final OrtEnvironment env;
    private final OrtSession session;
    private final WordPieceTokenizer tokenizer;
    private final boolean wantsTokenTypes;
    private final String name;

    public OnnxCrossEncoder(Path modelDir, int maxTokens, int intraOpThreads) {
        Path model = modelDir.resolve("model.onnx");
        Path tok = modelDir.resolve("tokenizer.json");
        if (!Files.isRegularFile(model) || !Files.isRegularFile(tok)) {
            throw new IllegalStateException("ONNX reranker model not found: expected model.onnx and tokenizer.json in "
                + modelDir.toAbsolutePath() + " (see README: scripts/fetch-model.sh)");
        }
        try {
            this.tokenizer = WordPieceTokenizer.fromTokenizerJson(tok, maxTokens);
            this.env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            if (intraOpThreads > 0) {
                opts.setIntraOpNumThreads(intraOpThreads);
            }
            this.session = env.createSession(model.toString(), opts);
        } catch (IOException | OrtException e) {
            throw new IllegalStateException("could not load ONNX reranker from " + modelDir, e);
        }
        this.wantsTokenTypes = session.getInputNames().contains("token_type_ids");
        this.name = "onnx:" + modelDir.getFileName();
    }

    @Override
    public List<Double> score(String question, List<String> passages) {
        List<Double> out = new ArrayList<>(passages.size());
        for (int i = 0; i < passages.size(); i += BATCH) {
            out.addAll(scoreBatch(question, passages.subList(i, Math.min(passages.size(), i + BATCH))));
        }
        return out;
    }

    private List<Double> scoreBatch(String question, List<String> passages) {
        List<PairEncoding> enc = passages.stream().map(p -> tokenizer.encodePair(question, p)).toList();
        int len = enc.stream().mapToInt(e -> e.inputIds().length).max().orElse(3);
        int n = passages.size();
        long[][] ids = new long[n][len];
        long[][] mask = new long[n][len];
        long[][] types = new long[n][len];
        for (int b = 0; b < n; b++) {
            PairEncoding e = enc.get(b);
            System.arraycopy(e.inputIds(), 0, ids[b], 0, e.inputIds().length);
            System.arraycopy(e.attentionMask(), 0, mask[b], 0, e.attentionMask().length);
            System.arraycopy(e.tokenTypeIds(), 0, types[b], 0, e.tokenTypeIds().length);
        }
        Map<String, OnnxTensor> inputs = new HashMap<>();
        try {
            inputs.put("input_ids", OnnxTensor.createTensor(env, ids));
            inputs.put("attention_mask", OnnxTensor.createTensor(env, mask));
            if (wantsTokenTypes) {
                inputs.put("token_type_ids", OnnxTensor.createTensor(env, types));
            }
            try (OrtSession.Result result = session.run(inputs)) {
                float[][] logits = (float[][]) result.get(0).getValue();
                List<Double> scores = new ArrayList<>(n);
                for (float[] row : logits) {
                    scores.add((double) row[0]);
                }
                return scores;
            }
        } catch (OrtException e) {
            throw new IllegalStateException("ONNX reranking failed", e);
        } finally {
            inputs.values().forEach(OnnxTensor::close);
        }
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void destroy() throws OrtException {
        session.close();
    }
}
