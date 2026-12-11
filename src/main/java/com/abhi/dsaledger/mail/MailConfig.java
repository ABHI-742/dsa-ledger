package com.abhi.dsaledger.mail;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;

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
                yield email -> {
                    try {
                        MimeMessage m = sender.createMimeMessage();
                        MimeMessageHelper h = new MimeMessageHelper(m, false, "UTF-8");
                        h.setFrom(from);
                        h.setTo(email.to());
                        h.setSubject(email.subject());
                        h.setText(email.body(), false);
                        for (var header : email.headers().entrySet()) {
                            m.setHeader(header.getKey(), header.getValue());
                        }
                        sender.send(m);
                    } catch (MessagingException e) {
                        throw new MailPreparationException("could not build the email", e);
                    }
                };
            }
            case "log" -> {
                log.warn("Mail provider is 'log': emails, including password reset links, are written to the "
                    + "log. Set MAIL_PROVIDER=smtp outside local development.");
                yield email -> log.info("Email to {} | {}\n{}", email.to(), email.subject(), email.body());
            }
            default -> throw new IllegalStateException("dsaledger.mail.provider must be smtp or log, got '"
                + props.mail().provider() + "'");
        };
    }
}
