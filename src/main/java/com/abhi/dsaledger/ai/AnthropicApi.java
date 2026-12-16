package com.abhi.dsaledger.ai;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;
import tools.jackson.databind.JsonNode;

/** Anthropic's Messages API (the version header and key are set on the underlying RestClient). */
@HttpExchange(contentType = MediaType.APPLICATION_JSON_VALUE, accept = MediaType.APPLICATION_JSON_VALUE)
interface AnthropicApi {

    @PostExchange("/v1/messages")
    JsonNode messages(@RequestBody Object request);
}
