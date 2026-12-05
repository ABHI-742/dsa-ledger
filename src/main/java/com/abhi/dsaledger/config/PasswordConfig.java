package com.abhi.dsaledger.config;

import java.util.LinkedHashMap;
import java.util.Map;

import com.abhi.dsaledger.auth.BreachedPasswords;
import java.time.Duration;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.security.crypto.scrypt.SCryptPasswordEncoder;

/**
 * Password hashing behind Spring Security's {@link PasswordEncoder} interface, so the algorithm is a setting,
 * not a code change. {@link DelegatingPasswordEncoder} stores each hash with its algorithm as a prefix
 * ({@code {bcrypt}$2a$12$...}, {@code {argon2}$argon2id$...}), picks the matching encoder to verify, and reports
 * through {@code upgradeEncoding} when a stored hash uses another algorithm or a weaker bcrypt cost. The login
 * flow re-hashes those on the user's next successful login (see {@code AccountService.updatePassword}).
 *
 * <p>Only modern algorithms are registered: hashes in legacy formats (MD5, SHA-1, plain text) are refused.
 * Work factors follow the OWASP Password Storage Cheat Sheet:
 * <ul>
 *   <li>bcrypt: cost 12 by default (2^12 rounds, about a quarter second per hash on a current server core);
 *       anything below 10 is refused outside tests;</li>
 *   <li>Argon2id: 19 MiB memory, 2 iterations, 1 lane, 16-byte salt, 32-byte hash;</li>
 *   <li>PBKDF2-HMAC-SHA256: 600,000 iterations;</li>
 *   <li>scrypt: N=2^16, r=8, p=2 (64 MiB per hash).</li>
 * </ul>
 * Raising any of these later is safe: {@code upgradeEncoding} sees the weaker stored parameters and the hash is
 * redone at the next login.
 */
@Configuration
public class PasswordConfig {

    /** The lowest bcrypt cost accepted in a running service; tests go lower to stay fast. */
    public static final int MIN_BCRYPT_STRENGTH = 10;

    @Bean
    PasswordEncoder passwordEncoder(DsaLedgerProperties props, Environment env) {
        int strength = props.password().bcryptStrength();
        // Test suites set allow-low-cost (not a documented setting) so hundreds of sign-ups stay fast.
        if (strength < MIN_BCRYPT_STRENGTH
            && !env.getProperty("dsaledger.password.allow-low-cost", Boolean.class, false)) {
            throw new IllegalStateException("dsaledger.password.bcrypt-strength must be at least "
                + MIN_BCRYPT_STRENGTH + ", got " + strength);
        }
        return create(props.password().encoder(), strength);
    }

    /**
     * {@code dsaledger.password.breach-check}: {@code hibp} (Have I Been Pwned range API, k-anonymity) or
     * {@code off}. Short timeouts and a circuit breaker keep a slow or absent service from slowing sign-ups.
     */
    @Bean
    BreachedPasswords breachedPasswords(DsaLedgerProperties props, RestClient.Builder builder,
                                        MeterRegistry meters) {
        DsaLedgerProperties.Password p = props.password();
        return switch (p.breachCheck() == null ? "off" : p.breachCheck()) {
            case "off" -> BreachedPasswords.DISABLED;
            case "hibp" -> {
                SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
                factory.setConnectTimeout(p.breachCheckTimeout());
                factory.setReadTimeout(p.breachCheckTimeout());
                RestClient http = builder.clone().baseUrl(p.breachCheckUrl()).requestFactory(factory)
                    .defaultHeader(HttpHeaders.USER_AGENT, "dsa-ledger-password-check").build();
                // Open after half of the last 20 calls failed or were slow; try again after a minute.
                CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                    .slidingWindowSize(20).minimumNumberOfCalls(5).failureRateThreshold(50)
                    .slowCallDurationThreshold(p.breachCheckTimeout()).slowCallRateThreshold(50)
                    .waitDurationInOpenState(Duration.ofMinutes(1)).build());
                TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);
                yield new BreachedPasswords.Hibp(http, breakers.circuitBreaker("hibp"), meters);
            }
            default -> throw new IllegalStateException("dsaledger.password.breach-check must be hibp or off, got '"
                + p.breachCheck() + "'");
        };
    }

    public static DelegatingPasswordEncoder create(String encoderId, int bcryptStrength) {
        Map<String, PasswordEncoder> encoders = new LinkedHashMap<>();
        encoders.put("bcrypt", new BCryptPasswordEncoder(bcryptStrength));
        encoders.put("argon2", new Argon2PasswordEncoder(16, 32, 1, 19 * 1024, 2));
        encoders.put("pbkdf2", new Pbkdf2PasswordEncoder("", 16, 600_000,
            Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256));
        encoders.put("scrypt", new SCryptPasswordEncoder(65_536, 8, 2, 32, 16));
        if (!encoders.containsKey(encoderId)) {
            throw new IllegalStateException("dsaledger.password.encoder must be one of " + encoders.keySet()
                + ", got '" + encoderId + "'");
        }
        DelegatingPasswordEncoder delegating = new DelegatingPasswordEncoder(encoderId, encoders);
        // Hashes written before prefixes were used are plain bcrypt; they verify, and get upgraded at next login.
        delegating.setDefaultPasswordEncoderForMatches(new BCryptPasswordEncoder());
        return delegating;
    }
}
