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
import com.abhi.dsaledger.ai.WordPieceTokenizer.Encoding;
import org.springframework.beans.factory.DisposableBean;

/**
 * Sentence embeddings from a local ONNX export of a BERT-family sentence-transformer
 * (all-MiniLM-L6-v2 by default: 384 dimensions, ~90 MB, CPU only, no network at runtime).
 * Pipeline: WordPiece tokenise, pad the batch, run the encoder, mean-pool the last hidden state over
 * real (unpadded) tokens, L2-normalise. That pooling is what the model was trained with.
 */
public class OnnxEmbeddingClient implements EmbeddingClient, DisposableBean {

    private static final int BATCH = 32;

    private final OrtEnvironment env;
    private final OrtSession session;
    private final WordPieceTokenizer tokenizer;
    private final boolean wantsTokenTypes;
    private final int dimensions;
    private final String name;

    public OnnxEmbeddingClient(Path modelDir, int maxTokens, int intraOpThreads, int dimensions) {
        Path model = modelDir.resolve("model.onnx");
        Path tok = modelDir.resolve("tokenizer.json");
        if (!Files.isRegularFile(model) || !Files.isRegularFile(tok)) {
            throw new IllegalStateException("ONNX embedding model not found: expected model.onnx and tokenizer.json in "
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
            throw new IllegalStateException("could not load ONNX model from " + modelDir, e);
        }
        this.wantsTokenTypes = session.getInputNames().contains("token_type_ids");
        this.dimensions = dimensions;
        this.name = "onnx:" + modelDir.getFileName();
        // Fail at startup, not on the first request, if the model's width does not match the column.
        int actual = embed(List.of("dimension check")).get(0).length;
        if (actual != dimensions) {
            throw new IllegalStateException("model produces " + actual + " dimensions, configured " + dimensions);
        }
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i += BATCH) {
            out.addAll(embedBatch(texts.subList(i, Math.min(texts.size(), i + BATCH))));
        }
        return out;
    }

    private List<float[]> embedBatch(List<String> texts) {
        List<Encoding> enc = texts.stream().map(tokenizer::encode).toList();
        int len = enc.stream().mapToInt(e -> e.inputIds().length).max().orElse(2);
        long[][] ids = new long[texts.size()][len];
        long[][] mask = new long[texts.size()][len];
        for (int b = 0; b < enc.size(); b++) {
            System.arraycopy(enc.get(b).inputIds(), 0, ids[b], 0, enc.get(b).inputIds().length);
            System.arraycopy(enc.get(b).attentionMask(), 0, mask[b], 0, enc.get(b).attentionMask().length);
        }
        Map<String, OnnxTensor> inputs = new HashMap<>();
        try {
            inputs.put("input_ids", OnnxTensor.createTensor(env, ids));
            inputs.put("attention_mask", OnnxTensor.createTensor(env, mask));
            if (wantsTokenTypes) {
                inputs.put("token_type_ids", OnnxTensor.createTensor(env, new long[texts.size()][len]));
            }
            try (OrtSession.Result result = session.run(inputs)) {
                float[][][] hidden = (float[][][]) result.get(0).getValue();
                List<float[]> vectors = new ArrayList<>(texts.size());
                for (int b = 0; b < texts.size(); b++) {
                    vectors.add(meanPoolNormalised(hidden[b], mask[b]));
                }
                return vectors;
            }
        } catch (OrtException e) {
            throw new IllegalStateException("ONNX inference failed", e);
        } finally {
            inputs.values().forEach(OnnxTensor::close);
        }
    }

    static float[] meanPoolNormalised(float[][] tokens, long[] mask) {
        int dims = tokens[0].length;
        float[] v = new float[dims];
        int count = 0;
        for (int t = 0; t < tokens.length; t++) {
            if (mask[t] == 0) {
                continue;
            }
            count++;
            for (int d = 0; d < dims; d++) {
                v[d] += tokens[t][d];
            }
        }
        double norm = 0;
        for (int d = 0; d < dims; d++) {
            v[d] /= Math.max(count, 1);
            norm += v[d] * v[d];
        }
        float inv = norm == 0 ? 0f : (float) (1 / Math.sqrt(norm));
        for (int d = 0; d < dims; d++) {
            v[d] *= inv;
        }
        return v;
    }

    @Override
    public int dimensions() {
        return dimensions;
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
