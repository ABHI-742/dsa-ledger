package com.abhi.dsaledger.auth;

import org.jspecify.annotations.Nullable;

import jakarta.servlet.http.HttpServletRequest;

/** Where a session was started or last refreshed from, as shown in the session list. */
public record ClientInfo(@Nullable String ip, @Nullable String userAgent) {

    public static final ClientInfo UNKNOWN = new ClientInfo(null, null);

    public static ClientInfo of(HttpServletRequest request) {
        return new ClientInfo(cut(request.getRemoteAddr(), 64), cut(request.getHeader("User-Agent"), 200));
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
