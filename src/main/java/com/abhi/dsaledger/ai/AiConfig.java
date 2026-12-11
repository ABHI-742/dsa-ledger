package com.abhi.dsaledger.ai;

import java.time.Duration;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

/** Picks the embedding and LLM backends from config. Misconfiguration fails at startup, not on the first request. */
@Configuration
public class AiConfig {

    private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

    @Bean
    EmbeddingClient embeddingClient(DsaLedgerProperties props, RestClient.Builder builder) {
        DsaLedgerProperties.Embedding e = props.embedding();
        EmbeddingClient client = switch (e.provider()) {
            case "hashing" -> new HashingEmbeddingClient(e.dimensions());
            case "onnx" -> new OnnxEmbeddingClient(java.nio.file.Path.of(e.modelDir()), e.maxTokens(),
                e.threads(), e.dimensions());
            case "openai" -> {
                require(e.apiKey(), "EMBEDDING_API_KEY");
                RestClient http = builder.clone().baseUrl(e.baseUrl())
                    .requestFactory(timeouts(Duration.ofSeconds(30)))
                    .defaultHeader("Authorization", "Bearer " + e.apiKey())
                    .build();
                yield new OpenAiEmbeddingClient(http, e.model(), e.dimensions());
            }
            default -> throw new IllegalStateException("unknown dsaledger.embedding.provider: " + e.provider());
        };
        log.info("Embedding provider: {} ({} dimensions)", client.name(), client.dimensions());
        return client;
    }

    @Bean
    Reranker reranker(DsaLedgerProperties props) {
        DsaLedgerProperties.Rag r = props.rag();
        Reranker reranker = switch (r.reranker()) {
            case "none" -> Reranker.NONE;
            case "onnx" -> new OnnxCrossEncoder(java.nio.file.Path.of(r.rerankerModelDir()), r.rerankerMaxTokens(),
                props.embedding().threads());
            default -> throw new IllegalStateException("unknown dsaledger.rag.reranker: " + r.reranker());
        };
        log.info("Reranker: {}", reranker.name());
        return reranker;
    }

    @Bean
    LlmClient llmClient(DsaLedgerProperties props, RestClient.Builder builder, ObservationRegistry observations,
                        MeterRegistry meters) {
        DsaLedgerProperties.Llm l = props.llm();
        LlmClient client = switch (l.provider()) {
            case "none" -> LlmClient.NONE;
            case "openai" -> {
                require(l.apiKey(), "LLM_API_KEY");
                require(l.model(), "LLM_MODEL");
                String base = StringUtils.hasText(l.baseUrl()) ? l.baseUrl() : "https://api.openai.com/v1";
                RestClient http = builder.clone().baseUrl(base)
                    .requestFactory(timeouts(l.timeout()))
                    .defaultHeader("Authorization", "Bearer " + l.apiKey())
                    .build();
                yield new OpenAiChatClient(http, l.model(), l.maxTokens(), l.tools());
            }
            case "anthropic" -> {
                require(l.apiKey(), "LLM_API_KEY");
                require(l.model(), "LLM_MODEL");
                String base = StringUtils.hasText(l.baseUrl()) ? l.baseUrl() : "https://api.anthropic.com";
                RestClient http = builder.clone().baseUrl(base)
                    .requestFactory(timeouts(l.timeout()))
                    .defaultHeader("x-api-key", l.apiKey())
                    .defaultHeader("anthropic-version", "2023-06-01")
                    .build();
                yield new AnthropicClient(http, l.model(), l.maxTokens(), l.promptCache());
            }
            default -> throw new IllegalStateException("unknown dsaledger.llm.provider: " + l.provider());
        };
        log.info("LLM provider: {} (tools: {})", client.name(), client.enabled() && client.supportsTools());
        return client.enabled() ? new ObservedLlmClient(client, observations, meters) : client;
    }

    private static void require(String value, String env) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalStateException(env + " must be set for the selected provider");
        }
    }

    private static SimpleClientHttpRequestFactory timeouts(Duration read) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(Duration.ofSeconds(5));
        f.setReadTimeout(read);
        return f;
    }
}
