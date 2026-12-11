package com.abhi.dsaledger.mail;

import java.util.Map;

/** Sends one plain-text email. Implementations throw on failure so the calling job is retried. */
@FunctionalInterface
public interface Mailer {

    /** {@code headers}: extra headers such as List-Unsubscribe; may be empty. */
    record Email(String to, String subject, String body, Map<String, String> headers) {
        public Email {
            headers = headers == null ? Map.of() : Map.copyOf(headers);
        }
    }

    void send(Email email);

    default void send(String to, String subject, String body) {
        send(new Email(to, subject, body, Map.of()));
    }
}
