package com.abhi.dsaledger.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.OptionalLong;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;

/**
 * Checks a password against the Have I Been Pwned "Pwned Passwords" corpus (hundreds of millions of passwords
 * from real breaches) with the k-anonymity range API: only the first 5 hex characters of the password's SHA-1
 * leave the server, the service answers with every suffix sharing that prefix, and the match happens here. The
 * {@code Add-Padding} header makes every answer about the same size, so even the response length says nothing.
 *
 * <p>The check fails open: if the service is slow (timeout) or down (circuit breaker open), the password is
 * judged by the local rules alone, and the miss is counted in {@code dsaledger.password.breach_check}.
 */
public interface BreachedPasswords {

    /** How often the password appears in breaches (0 = not found); empty when the check could not be made. */
    OptionalLong timesSeen(String password);

    BreachedPasswords DISABLED = password -> OptionalLong.empty();

    final class Hibp implements BreachedPasswords {

        private static final Logger log = LoggerFactory.getLogger(Hibp.class);

        private final RestClient http;
        private final CircuitBreaker breaker;
        private final MeterRegistry meters;

        /** {@code http} has the API's base URL, a User-Agent, and connect/read timeouts. */
        public Hibp(RestClient http, CircuitBreaker breaker, MeterRegistry meters) {
            this.http = http;
            this.breaker = breaker;
            this.meters = meters;
        }

        @Override
        public OptionalLong timesSeen(String password) {
            String sha1 = sha1(password);
            String prefix = sha1.substring(0, 5);
            String suffix = sha1.substring(5);
            try {
                String body = breaker.executeSupplier(() -> http.get().uri("/range/{prefix}", prefix)
                    .header("Add-Padding", "true").retrieve().body(String.class));
                long seen = 0;
                for (String line : body == null ? new String[0] : body.split("\r?\n")) {
                    int colon = line.indexOf(':');
                    if (colon > 0 && line.substring(0, colon).equalsIgnoreCase(suffix)) {
                        seen = Long.parseLong(line.substring(colon + 1).trim()); // padding lines have count 0
                        break;
                    }
                }
                meters.counter("dsaledger.password.breach_check", "outcome", seen > 0 ? "breached" : "clean")
                    .increment();
                return OptionalLong.of(seen);
            } catch (CallNotPermittedException e) {
                meters.counter("dsaledger.password.breach_check", "outcome", "circuit_open").increment();
                return OptionalLong.empty();
            } catch (RuntimeException e) {
                meters.counter("dsaledger.password.breach_check", "outcome", "error").increment();
                log.warn("Breached-password check unavailable, using local rules only: {}", e.getMessage());
                return OptionalLong.empty();
            }
        }

        static String sha1(String password) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1")
                    .digest(password.getBytes(StandardCharsets.UTF_8))).toUpperCase(Locale.ROOT);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
