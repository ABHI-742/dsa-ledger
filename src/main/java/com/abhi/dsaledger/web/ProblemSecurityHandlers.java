package com.abhi.dsaledger.web;

import java.io.IOException;
import java.net.URI;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

/**
 * 401 and 403 raised inside the security filter chain (no token, bad or expired token, wrong role) never
 * reach a controller, so {@link ApiExceptionHandler} cannot see them. These write the same problem JSON,
 * after Spring's bearer-token handlers have set the status and the RFC 6750 {@code WWW-Authenticate} header.
 */
@Component
public class ProblemSecurityHandlers {

    private final ObjectMapper json;
    private final BearerTokenAuthenticationEntryPoint bearerEntryPoint = new BearerTokenAuthenticationEntryPoint();
    private final BearerTokenAccessDeniedHandler bearerDenied = new BearerTokenAccessDeniedHandler();

    public ProblemSecurityHandlers(ObjectMapper json) {
        this.json = json;
    }

    public AuthenticationEntryPoint entryPoint() {
        return (request, response, e) -> {
            bearerEntryPoint.commence(request, response, e);
            boolean hadToken = request.getHeader("Authorization") != null;
            write(request, response, HttpStatus.UNAUTHORIZED,
                hadToken ? "the access token is invalid or expired" : "authentication required");
        };
    }

    public AccessDeniedHandler accessDeniedHandler() {
        return (request, response, e) -> {
            bearerDenied.handle(request, response, e);
            write(request, response, HttpStatus.FORBIDDEN, "not allowed");
        };
    }

    /** 403 for a token that may only be used to change the password (bootstrap admin before its first change). */
    public void passwordChangeRequired(HttpServletRequest request, HttpServletResponse response) throws IOException {
        write(request, response, HttpStatus.FORBIDDEN,
            "change your password first (POST /api/me/password); this token allows nothing else");
    }

    private void write(HttpServletRequest request, HttpServletResponse response, HttpStatus status, String detail)
        throws IOException {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setInstance(URI.create(request.getRequestURI()));
        pd.setProperty("requestId", MDC.get("requestId"));
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), pd);
    }
}
