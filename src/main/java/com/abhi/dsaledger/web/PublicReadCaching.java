package com.abhi.dsaledger.web;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.ShallowEtagHeaderFilter;

/**
 * Conditional GETs for the public reads (catalog, topics, lectures, leaderboards): an ETag over the body, so a client that
 * sends {@code If-None-Match} gets 304 with no body. {@code private, no-cache} lets the browser keep a copy but
 * revalidate every time, and {@code Vary: Authorization} keeps a signed-in answer (with "solved" flags) apart from
 * the anonymous one. Shared caches store nothing.
 */
@Configuration
public class PublicReadCaching {

    static final String[] PATHS = {"/api/problems", "/api/problems/*", "/api/topics", "/api/lectures",
        "/api/leaderboard", "/api/leaderboard/*"};

    @Bean
    FilterRegistrationBean<ShallowEtagHeaderFilter> publicReadEtags() {
        ShallowEtagHeaderFilter etags = new ShallowEtagHeaderFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                if ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod())) {
                    response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-cache");
                    response.addHeader(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION);
                    super.doFilterInternal(request, response, chain);
                } else {
                    chain.doFilter(request, response);
                }
            }
        };
        FilterRegistrationBean<ShallowEtagHeaderFilter> bean = new FilterRegistrationBean<>(etags);
        bean.addUrlPatterns(PATHS);
        return bean;
    }
}
