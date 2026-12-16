package com.abhi.dsaledger;

import java.time.Clock;

import com.abhi.dsaledger.mail.Mailer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.mail.MailSendException;

/**
 * Beans every integration test context shares: the test clock, and a mailer that keeps every message for tests to
 * read (filter by recipient). Top-level and imported by {@link IntegrationTestBase}, so Spring never also picks it up
 * as a nested default configuration of each test class.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestBeans {

    @Bean
    @Primary
    Clock testClock() {
        return IntegrationTestBase.CLOCK;
    }

    @Bean
    @Primary
    Mailer capturingMailer() {
        return email -> {
            if (IntegrationTestBase.FAIL_MAIL) {
                throw new MailSendException("mail server unavailable (test)");
            }
            IntegrationTestBase.SENT.add(
                new IntegrationTestBase.Mail(email.to(), email.subject(), email.body(), email.headers()));
        };
    }
}
