package com.abhi.dsaledger.web;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** Which links may be put in an {@code href}; see {@link WebUrl} for why each rule exists. */
public final class WebUrls {

    private WebUrls() {
    }

    /** True for an absolute http(s) URL with a host and no user info, whitespace or control characters. */
    public static boolean isSafe(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= ' ' || c == 0x7f || Character.isWhitespace(c) || Character.isISOControl(c)) {
                return false;
            }
        }
        try {
            URI u = new URI(value);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            return (scheme.equals("http") || scheme.equals("https"))
                && u.getHost() != null && !u.getHost().isEmpty()
                && u.getRawUserInfo() == null;
        } catch (URISyntaxException e) {
            return false;
        }
    }

    /** The value if {@link #isSafe}, else null: for links read back from storage. */
    public static String orNull(String value) {
        return isSafe(value) ? value : null;
    }
}
