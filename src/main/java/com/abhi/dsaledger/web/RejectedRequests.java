package com.abhi.dsaledger.web;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.web.firewall.RequestRejectedHandler;

/**
 * Requests Spring Security's firewall refuses (encoded slashes, "..", non-printable characters in headers) are
 * answered with the same problem+json body as every other error, instead of the servlet container's HTML page.
 */
@Configuration
public class RejectedRequests {

    private static final Logger log = LoggerFactory.getLogger(RejectedRequests.class);

    @Bean
    RequestRejectedHandler problemJsonRequestRejectedHandler() {
        return (request, response, e) -> {
            String requestId = MDC.get("requestId") != null ? MDC.get("requestId") : UUID.randomUUID().toString();
            log.info("Rejected request [{}]: {}", requestId, e.getMessage());
            response.setStatus(400);
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Bad Request\",\"status\":400,"
                + "\"detail\":\"the request was rejected\",\"requestId\":\"" + requestId + "\"}");
        };
    }
}
