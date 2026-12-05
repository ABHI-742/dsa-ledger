package com.abhi.dsaledger.auth;

import java.io.IOException;
import java.util.Set;

import com.abhi.dsaledger.web.ProblemSecurityHandlers;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A token with the {@code pcr} claim (an account that must change its password, such as the bootstrap admin
 * before its first change) may only read its profile, change the password, and log out. Everything else, admin
 * endpoints included, gets 403 until the password is changed and a new token is issued.
 */
public class PasswordChangeRequiredFilter extends OncePerRequestFilter {

    private static final Set<String> ALLOWED = Set.of("GET /api/me", "POST /api/me/password");

    private final ProblemSecurityHandlers problems;

    public PasswordChangeRequiredFilter(ProblemSecurityHandlers problems) {
        this.problems = problems;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a instanceof JwtAuthenticationToken jwt
            && Boolean.TRUE.equals(jwt.getToken().getClaimAsBoolean(TokenService.PASSWORD_CHANGE_CLAIM))
            && !request.getRequestURI().startsWith("/api/auth/")
            && !ALLOWED.contains(request.getMethod() + " " + request.getRequestURI())) {
            problems.passwordChangeRequired(request, response);
            return;
        }
        chain.doFilter(request, response);
    }
}
