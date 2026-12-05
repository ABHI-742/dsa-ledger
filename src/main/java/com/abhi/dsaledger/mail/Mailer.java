package com.abhi.dsaledger.mail;

/** Sends one plain-text email. Implementations throw on failure so the calling job is retried. */
public interface Mailer {

    void send(String to, String subject, String body);
}
