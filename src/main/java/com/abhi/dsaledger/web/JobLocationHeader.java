package com.abhi.dsaledger.web;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.RecordComponent;

import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * A 202 whose body names the job doing the work ({@code jobId}) gets {@code Location: /api/jobs/{jobId}}, where
 * the client polls for the outcome (RFC 9110, 15.3.3).
 */
@RestControllerAdvice
public class JobLocationHeader implements ResponseBodyAdvice<Object> {

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        Class<?> type = returnType.getParameterType();
        return type.isRecord() && jobIdOf(type) != null;
    }

    @Override
    public @Nullable Object beforeBodyWrite(@Nullable Object body, MethodParameter returnType, MediaType contentType,
                                  Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request,
                                  ServerHttpResponse response) {
        if (body != null && response instanceof ServletServerHttpResponse servlet
                && servlet.getServletResponse().getStatus() == 202) {
            try {
                RecordComponent jobId = jobIdOf(body.getClass());
                if (jobId != null) {
                    response.getHeaders().set(HttpHeaders.LOCATION, "/api/jobs/" + jobId.getAccessor().invoke(body));
                }
            } catch (ReflectiveOperationException e) {
                // no header: the body still carries the id
            }
        }
        return body;
    }

    private static @Nullable RecordComponent jobIdOf(Class<?> type) {
        if (!type.isRecord()) {
            return null;
        }
        for (RecordComponent c : type.getRecordComponents()) {
            if (c.getName().equals("jobId") && (c.getType() == long.class || c.getType() == Long.class)) {
                return c;
            }
        }
        return null;
    }
}
