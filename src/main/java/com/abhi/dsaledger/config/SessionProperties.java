package com.abhi.dsaledger.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Login sessions (refresh-token families).
 *
 * @param maxAge       absolute lifetime of a session, counted from login. Refreshing never extends it; after it
 *                     the user must log in again. The idle limit is {@code dsaledger.jwt.refresh-ttl}.
 * @param cookieSecure mark the refresh cookie {@code Secure} (sent over HTTPS only). Browsers treat
 *                     {@code http://localhost} as secure, so this stays on for local runs too.
 */
@ConfigurationProperties("dsaledger.session")
public record SessionProperties(@DefaultValue("P30D") Duration maxAge, @DefaultValue("true") boolean cookieSecure) {
}
