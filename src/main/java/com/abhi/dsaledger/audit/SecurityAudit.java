package com.abhi.dsaledger.audit;

import org.jspecify.annotations.Nullable;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.config.IsolatedWrites;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Security audit log: who did what to which account, when, and from where. Separate from the application log so
 * it can be queried (per user, per event type), kept for a fixed period, and protected from edits (a database
 * trigger refuses UPDATE on the table).
 *
 * <p>Called outside a transaction, each record is written in a transaction of its own. Called inside one, it joins it
 * through a savepoint (a failed write rolls back only itself) instead of taking a second pooled connection: with
 * every pooled connection held by a caller waiting for its second, nobody could proceed. If that outer transaction
 * rolls back, the record is written again on its own afterwards, so a refused request is still recorded. A failure to write is logged and counted but never
 * fails the user's request: losing availability of login because the audit table is unhappy would be worse.
 * Client IP, user agent and request ID are taken from the current request when there is one.
 */
@Service
public class SecurityAudit {

    public record Event(long id, Instant occurredAt, String type, Long userId, String username, String ip,
                        String userAgent, String requestId, Map<String, Object> details) {
    }

    private static final Logger log = LoggerFactory.getLogger(SecurityAudit.class);

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final IsolatedWrites isolated;
    private final TransactionTemplate newTx;
    private final Duration retention;

    public SecurityAudit(JdbcClient jdbc, ObjectMapper json, MeterRegistry meters,
                         PlatformTransactionManager txManager, DsaLedgerProperties props, IsolatedWrites isolated) {
        this.isolated = isolated;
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

    public void record(SecurityEventType type, @Nullable Long userId, @Nullable String username) {
        record(type, userId, username, Map.of());
    }

    public void record(SecurityEventType type, @Nullable Long userId, @Nullable String username,
                       Map<String, ?> details) {
        HttpServletRequest request = currentRequest();
        String ip = request == null ? null : truncate(request.getRemoteAddr(), 64);
        String userAgent = request == null ? null : truncate(request.getHeader("User-Agent"), 200);
        String detailJson;
        try {
            detailJson = details == null || details.isEmpty() ? null : json.writeValueAsString(details);
        } catch (JacksonException e) {
            detailJson = null;
        }
        String requestId = MDC.get("requestId");
        String name = truncate(username, 40);
        String detail = detailJson;
        Runnable insert = () -> jdbc.sql("""
            INSERT INTO security_event (type, user_id, username, ip, user_agent, request_id, details)
            VALUES (?, ?, ?, ?, ?, ?, ?::jsonb)
            """).param(type.name()).param(userId).param(name).param(ip).param(userAgent).param(requestId).param(detail).update();
        boolean inOuter = TransactionSynchronizationManager.isActualTransactionActive()
            && TransactionSynchronizationManager.isSynchronizationActive();
        if (write(isolated::run, insert, type, userId) && inOuter) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        write(work -> newTx.executeWithoutResult(s -> work.run()), insert, type, userId);
                    }
                }
            });
        }
    }

    private boolean write(java.util.function.Consumer<Runnable> tx, Runnable insert, SecurityEventType type,
                          @Nullable Long userId) {
        try {
            tx.accept(insert);
            meters.counter("dsaledger.audit.events", "type", type.name()).increment();
            return true;
        } catch (RuntimeException e) {
            meters.counter("dsaledger.audit.write_failures").increment();
            log.error("Could not write security event {} for user {}: {}", type, userId, e.getMessage());
            return false;
        }
    }

    /** Newest first. Any filter may be null. */
    public List<Event> find(@Nullable Long userId, @Nullable String type, int limit) {
        return find(userId, type, null, limit);
    }

    /**
     * Newest first; with {@code before} (the id of the last event of the previous page), the page after it.
     * Keyset paging: every page is an index range, however deep.
     */
    public List<Event> find(@Nullable Long userId, @Nullable String type, @Nullable Long before, int limit) {
        return jdbc.sql("""
            SELECT id, occurred_at, type, user_id, username, ip, user_agent, request_id, details::text
            FROM security_event
            WHERE (?::bigint IS NULL OR user_id = ?) AND (?::varchar IS NULL OR type = ?)
              AND (?::bigint IS NULL OR id < ?)
            ORDER BY id DESC LIMIT ?
            """).param(userId).param(userId).param(type).param(type).param(before).param(before).param(Math.max(1, Math.min(limit, 500))).query((rs, i) -> new Event(rs.getLong(1), rs.getTimestamp(2).toInstant(), rs.getString(3),
                (Long) rs.getObject(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                parse(rs.getString(9)))).list();
    }

    @Scheduled(cron = "0 17 4 * * *")
    @SchedulerLock(name = "security-event-purge")
    public void purgeOld() {
        int n = jdbc.sql("DELETE FROM security_event WHERE occurred_at < ?")
            .param(Timestamp.from(Instant.now().minus(retention))).update();
        log.info("Purged {} security events older than {}", n, retention);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String text) {
        if (text == null) {
            return Map.of();
        }
        try {
            return json.readValue(text, Map.class);
        } catch (JacksonException e) {
            return Map.of();
        }
    }

    private static @Nullable HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a ? a.getRequest() : null;
    }

    static @Nullable String truncate(@Nullable String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
