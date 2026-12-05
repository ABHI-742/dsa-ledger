package com.abhi.dsaledger.mail;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

/**
 * {@code dsaledger.mail.provider}:
 * <ul>
 *   <li>{@code smtp}: Spring's {@link JavaMailSender}, configured with {@code spring.mail.*} (SMTP_HOST, ...);</li>
 *   <li>{@code log}: writes each message, links included, to the application log. For local development only:
 *       anyone who can read the log could use a reset link. A warning says so at startup.</li>
 * </ul>
 */
@Configuration
public class MailConfig {

    private static final Logger log = LoggerFactory.getLogger(MailConfig.class);

    @Bean
    Mailer mailer(DsaLedgerProperties props, ObjectProvider<JavaMailSender> senders,
                  org.springframework.core.env.Environment env) {
        String from = props.mail().from();
        return switch (props.mail().provider()) {
            case "smtp" -> {
                JavaMailSender sender = senders.getIfAvailable();
                if (sender == null || !org.springframework.util.StringUtils.hasText(env.getProperty("spring.mail.host"))) {
                    throw new IllegalStateException("dsaledger.mail.provider=smtp needs spring.mail.host (SMTP_HOST)");
                }
                yield (to, subject, body) -> {
                    SimpleMailMessage m = new SimpleMailMessage();
                    m.setFrom(from);
                    m.setTo(to);
                    m.setSubject(subject);
                    m.setText(body);
                    sender.send(m);
                };
            }
            case "log" -> {
                log.warn("Mail provider is 'log': account emails, including password reset links, are written to the "
                    + "log. Set MAIL_PROVIDER=smtp outside local development.");
                yield (to, subject, body) -> log.info("Email to {} | {}\n{}", to, subject, body);
            }
            default -> throw new IllegalStateException("dsaledger.mail.provider must be smtp or log, got '"
                + props.mail().provider() + "'");
        };
    }
}
