package com.abhi.dsaledger.config;

import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Refuses to start against a real database server with the built-in development password. That default
 * ({@code DB_PASSWORD} unset) suits a laptop or Compose; anywhere else it means a forgotten secret.
 */
@Component
public class DatabasePasswordCheck {

    static final String DEV_PASSWORD = "dsaledger";
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "postgres");

    public DatabasePasswordCheck(@Value("${spring.datasource.url}") String url,
                                 @Value("${spring.datasource.password:}") String password) {
        check(url, password);
    }

    static void check(String url, String password) {
        if (!DEV_PASSWORD.equals(password)) {
            return;
        }
        String host = host(url);
        if (host != null && !LOCAL_HOSTS.contains(host)) {
            throw new IllegalStateException("DB_PASSWORD is the development default, but the database is " + host
                + ": set DB_PASSWORD");
        }
    }

    static @Nullable String host(@Nullable String jdbcUrl) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:")) {
            return null;
        }
        try {
            return URI.create(jdbcUrl.substring(5)).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
