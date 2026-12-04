package com.abhi.dsaledger.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Any OpenAI-compatible POST {base}/embeddings endpoint. Asks for exactly {@code dimensions} so vectors fit the column. */
public class OpenAiEmbeddingClient implements EmbeddingClient {

    private final RestClient http;
    private final String model;
    private final int dimensions;

    public OpenAiEmbeddingClient(RestClient http, String model, int dimensions) {
        this.http = http;
        this.model = model;
        this.dimensions = dimensions;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        JsonNode body = http.post().uri("/embeddings")
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of("model", model, "input", texts, "dimensions", dimensions))
            .retrieve()
            .body(JsonNode.class);
        JsonNode data = body == null ? null : body.path("data");
        if (data == null || !data.isArray() || data.size() != texts.size()) {
            throw new IllegalStateException("embedding response did not contain " + texts.size() + " vectors");
        }
        List<float[]> out = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            out.add(null);
        }
        for (JsonNode item : data) {
            JsonNode e = item.path("embedding");
            if (e.size() != dimensions) {
                throw new IllegalStateException("expected " + dimensions + " dimensions, got " + e.size());
            }
            float[] v = new float[dimensions];
            for (int j = 0; j < dimensions; j++) {
                v[j] = (float) e.get(j).asDouble();
            }
            out.set(item.path("index").asInt(), normalise(v));
        }
        return out;
    }

    private static float[] normalise(float[] v) {
        double n = 0;
        for (float x : v) {
            n += x * x;
        }
        if (n == 0) {
            return v;
        }
        float inv = (float) (1 / Math.sqrt(n));
        for (int i = 0; i < v.length; i++) {
            v[i] *= inv;
        }
        return v;
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    @Override
    public String name() {
        return "openai:" + model;
    }
}
