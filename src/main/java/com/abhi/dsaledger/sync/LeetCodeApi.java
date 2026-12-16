package com.abhi.dsaledger.sync;

import java.util.Map;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.service.annotation.HttpExchange;
import org.springframework.web.service.annotation.PostExchange;
import tools.jackson.databind.JsonNode;

/** LeetCode's public GraphQL endpoint. */
@HttpExchange(contentType = MediaType.APPLICATION_JSON_VALUE, accept = MediaType.APPLICATION_JSON_VALUE)
interface LeetCodeApi {

    @PostExchange("/graphql")
    JsonNode graphql(@RequestBody Map<String, Object> request);
}
