package com.abhi.dsaledger.ai;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;
import tools.jackson.databind.JsonNode;

/** The OpenAI-compatible endpoints this app calls (relative to the configured base URL, e.g. .../v1). */
@HttpExchange(contentType = MediaType.APPLICATION_JSON_VALUE, accept = MediaType.APPLICATION_JSON_VALUE)
interface OpenAiApi {

    @PostExchange("/chat/completions")
    JsonNode chatCompletions(@RequestBody Object request);

    @PostExchange("/embeddings")
    JsonNode embeddings(@RequestBody Object request);
}
