package com.abhi.dsaledger.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebUrlsTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "https://leetcode.com/problems/two-sum/",
        "http://media.example/lecture.mp4",
        "HTTPS://www.youtube.com/watch?v=abc&t=1s",
        "https://example.com:8443/a?b=c#d"})
    void acceptsHttpAndHttpsLinks(String url) {
        assertThat(WebUrls.isSafe(url)).isTrue();
        assertThat(WebUrls.orNull(url)).isEqualTo(url);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "javascript:alert(document.cookie)",
        "JavaScript:alert(1)",
        "data:text/html,<script>alert(1)</script>",
        "vbscript:msgbox(1)",
        "file:///etc/passwd",
        "ftp://example.com/x",
        " javascript:alert(1)",          // browsers strip leading spaces
        "java\tscript:alert(1)",          // ... and tabs inside the scheme
        "https://example.com/\nx",
        "https://trusted.example@evil.example/",
        "//evil.example/x",               // scheme-relative
        "/relative/path",
        "https:///no-host",
        "https://",
        "not a url",
        ""})
    void refusesEverythingElse(String url) {
        assertThat(WebUrls.isSafe(url)).isFalse();
        assertThat(WebUrls.orNull(url)).isNull();
    }
}
