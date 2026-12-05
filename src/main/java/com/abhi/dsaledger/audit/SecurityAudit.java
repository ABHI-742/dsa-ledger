package com.abhi.dsaledger.audit;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Security audit log: who did what to which account, when, and from where. Separate from the application log so
 * it can be queried (per user, per event type), kept for a fixed period, and protected from edits (a database
 * trigger refuses UPDATE on the table).
 *
 * <p>Each record is written in its own transaction ({@code REQUIRES_NEW}), so a failed login is recorded even
 * though the request ends in an exception and rolls back. A failure to write is logged and counted but never
 * fails the user's request: losing availability of login because the audit table is unhappy would be worse.
 * Client IP, user agent and request ID are taken from the current request when there is one.
 */
@Service
public class SecurityAudit {

    public record Event(long id, Instant occurredAt, String type, Long userId, String username, String ip,
                        String userAgent, String requestId, Map<String, Object> details) {
    }

    private static final Logger log = LoggerFactory.getLogger(SecurityAudit.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final TransactionTemplate newTx;
    private final Duration retention;

    public SecurityAudit(JdbcTemplate jdbc, ObjectMapper json, MeterRegistry meters,
                         PlatformTransactionManager txManager, DsaLedgerProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.meters = meters;
        this.newTx = new TransactionTemplate(txManager);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.retention = props.audit().retention();
    }

    /** A staff action (content or job change): recorded against the staff member who did it. */
    public void recordStaffAction(SecurityEventType type, org.springframework.security.oauth2.jwt.Jwt actor,
                                  Map<String, ?> details) {
        record(type, com.abhi.dsaledger.auth.CurrentUser.id(actor), actor.getClaimAsString("username"), details);
    }

    public void record(SecurityEventType type, Long userId, String username) {
        record(type, userId, username, Map.of());
    }

    public void record(SecurityEventType type, Long userId, String username, Map<String, ?> details) {
        HttpServletRequest request = currentRequest();
        String ip = request == null ? null : truncate(request.getRemoteAddr(), 64);
        String userAgent = request == null ? null : truncate(request.getHeader("User-Agent"), 200);
        try {
            String detailJson = details == null || details.isEmpty() ? null : json.writeValueAsString(details);
            newTx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO security_event (type, user_id, username, ip, user_agent, request_id, details)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
                """, type.name(), userId, truncate(username, 40), ip, userAgent, MDC.get("requestId"), detailJson));
            meters.counter("dsaledger.audit.events", "type", type.name()).increment();
        } catch (JsonProcessingException | RuntimeException e) {
            meters.counter("dsaledger.audit.write_failures").increment();
            log.error("Could not write security event {} for user {}: {}", type, userId, e.getMessage());
        }
    }

    /** Newest first. Any filter may be null. */
    public List<Event> find(Long userId, String type, int limit) {
        return jdbc.query("""
            SELECT id, occurred_at, type, user_id, username, ip, user_agent, request_id, details::text
            FROM security_event
            WHERE (?::bigint IS NULL OR user_id = ?) AND (?::varchar IS NULL OR type = ?)
            ORDER BY occurred_at DESC, id DESC LIMIT ?
            """, (rs, i) -> new Event(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getString(3),
                (Long) rs.getObject(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                parse(rs.getString(9))),
            userId, userId, type, type, Math.max(1, Math.min(limit, 500)));
    }

    @Scheduled(cron = "0 17 4 * * *")
    @SchedulerLock(name = "security-event-purge")
    public void purgeOld() {
        int n = jdbc.update("DELETE FROM security_event WHERE occurred_at < ?",
            Timestamp.from(Instant.now().minus(retention)));
        log.info("Purged {} security events older than {}", n, retention);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String text) {
        if (text == null) {
            return Map.of();
        }
        try {
            return json.readValue(text, Map.class);
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a ? a.getRequest() : null;
    }

    static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
