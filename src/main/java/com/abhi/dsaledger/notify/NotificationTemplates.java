package com.abhi.dsaledger.notify;

import org.jspecify.annotations.Nullable;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import com.abhi.dsaledger.auth.AccountRecoveryWindow;
import com.abhi.dsaledger.auth.AccountTokens;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.insights.InsightsCalculator.Report;
import com.abhi.dsaledger.insights.ProgressReports;
import com.abhi.dsaledger.insights.UserTimeZones;
import com.abhi.dsaledger.leaderboard.LeaderboardService;
import com.abhi.dsaledger.user.AppUser;
import tools.jackson.databind.JsonNode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Turns a notification into an email, at send time: links carry tokens created now (so none is ever stored), and
 * reminders and digests use the user's data as it is when they go out. A message that no longer applies (the
 * address was verified meanwhile, today's problem is already solved) is skipped with a reason.
 */
@Component
public class NotificationTemplates {

    /** What to send, or why not. */
    public sealed interface Outcome permits Message, Skip {
    }

    public record Message(String subject, String body, Map<String, String> headers) implements Outcome {
    }

    public record Skip(String reason) implements Outcome {
    }

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm (VV)", Locale.ENGLISH);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

    private final AccountTokens tokens;
    private final DsaLedgerProperties.Account account;
    private final NotificationPreferences preferences;
    private final ProgressReports reports;
    private final LeaderboardService leaderboard;
    private final UserTimeZones zones;
    private final JdbcClient jdbc;
    private final java.time.Clock clock;
    private com.abhi.dsaledger.review.ReviewService reviews;

    @org.springframework.beans.factory.annotation.Autowired
    void setReviews(com.abhi.dsaledger.review.ReviewService reviews) {
        this.reviews = reviews;
    }

    public NotificationTemplates(AccountTokens tokens, DsaLedgerProperties props, NotificationPreferences preferences,
                                 ProgressReports reports, LeaderboardService leaderboard, UserTimeZones zones,
                                 JdbcClient jdbc, java.time.Clock clock) {
        this.clock = clock;
        this.tokens = tokens;
        this.account = props.account();
        this.preferences = preferences;
        this.reports = reports;
        this.leaderboard = leaderboard;
        this.zones = zones;
        this.jdbc = jdbc;
    }

    /** For previews and tests: links are issued as for a message with no id of its own. */
    public Outcome render(NotificationType type, AppUser user, JsonNode params) {
        return render(type, user, params, -1);
    }

    /**
     * Renders one notification. Links in it are issued for {@code notificationId}, so rendering the same
     * notification again (a retried send) repeats the same link instead of cancelling the first one.
     */
    public Outcome render(NotificationType type, AppUser user, JsonNode params, long notificationId) {
        String hello = "Hello " + user.getUsername() + ",\n\n";
        return switch (type) {
            case VERIFY_EMAIL -> {
                if (user.isEmailVerified()) {
                    yield new Skip("already verified");
                }
                String token = issue(notificationId, user, AccountTokens.Purpose.VERIFY_EMAIL, user.getEmail(),
                    account.verifyTokenTtl());
                yield message(type, user, "Confirm your email for DSA Ledger", hello + """
                    Confirm this address so you can use it to reset your password:

                    %s/#verify-email=%s

                    The link works once and expires in %s. If you did not add this address, ignore this email.
                    """.formatted(base(), token, human(account.verifyTokenTtl())));
            }
            case PASSWORD_RESET -> {
                String token = issue(notificationId, user, AccountTokens.Purpose.PASSWORD_RESET, user.getEmail(),
                    account.resetTokenTtl());
                yield message(type, user, "Reset your DSA Ledger password", hello + """
                    Someone asked to reset the password of your account. To choose a new one, open:

                    %s/#reset-password=%s

                    The link works once and expires in %s. Resetting logs you out on every device.
                    If you did not ask for this, ignore this email: your password stays as it is.
                    """.formatted(base(), token, human(account.resetTokenTtl())));
            }
            case PASSWORD_CHANGED -> message(type, user, "Your DSA Ledger password was changed", hello + """
                The password of your account was just changed, and every session was logged out.

                If this was not you, reset your password now at %s/ (Account, "Forgot password").
                """.formatted(base()));
            case EMAIL_CHANGED -> {
                String previous = jdbc.sql("SELECT previous_email FROM app_user WHERE id = ?").param(user.getId())
                    .query((rs, i) -> rs.getString(1)).list().stream().findFirst().orElse(null);
                if (previous == null) {
                    yield new Skip("the change was already undone");
                }
                String token = issue(notificationId, user, AccountTokens.Purpose.REVERT_EMAIL, previous,
                    AccountRecoveryWindow.REVERT);
                yield message(type, user, "The email address of your DSA Ledger account was changed", hello + """
                    The email address of your account was changed to %s.

                    If this was not you, undo it here:

                    %s/#revert-email=%s

                    That puts this address back, logs out every session and sends a password reset link to this
                    address, so whoever made the change can no longer sign in. The link works once and expires in
                    %s. Until then, notices about your password also come to this address.
                    """.formatted(params.path("newAddress").asString("a new address"), base(), token,
                    human(AccountRecoveryWindow.REVERT)));
            }
            case ACCOUNT_LOCKED -> message(type, user, "Sign-in to your DSA Ledger account was locked", hello + """
                After several wrong passwords in a row, sign-in to your account is locked for %s.
                The last attempt came from %s.

                If this was you, wait and try again, or reset your password. If it was not, someone is guessing your
                password: make sure it is one you use nowhere else.
                """.formatted(lockFor(params.path("lockSeconds").asLong(60)),
                params.path("ip").asString("an unknown address")));
            case SESSION_REUSED -> message(type, user, "A stolen DSA Ledger session was ended", hello + """
                A sign-in session of your account was used from two places at once, which happens when its token was
                copied. The session was ended on every device that used it.

                If you did not just get logged out unexpectedly, change your password at %s/ and review your
                sessions under Account.
                """.formatted(base()));
            case NEW_SIGN_IN -> message(type, user, "New sign-in to your DSA Ledger account", hello + """
                Your account was signed in to from a browser or device it has not used before:

                  When:    %s
                  Browser: %s
                  Address: %s

                If this was you, there is nothing to do. If not, change your password now and end the session under
                Account, Sessions.
                """.formatted(when(user, params.path("at").asString(null)), params.path("browser").asString("unknown"),
                params.path("ip").asString("unknown")));
            case SYNC_FAILED -> message(type, user, "Your LeetCode sync failed", hello + """
                DSA Ledger could not read the recent solves of LeetCode user "%s":

                  %s

                Check the username under Progress, or try again later. Automatic syncs keep running.
                """.formatted(params.path("leetcodeUsername").asString("?"), params.path("error").asString("unknown error")));
            case SYNC_COMPLETED -> {
                int n = params.path("newlySolved").asInt();
                yield message(type, user, "LeetCode sync: %d new solve%s recorded".formatted(n, n == 1 ? "" : "s"),
                    hello + """
                        Your LeetCode sync recorded %d new solve%s for "%s". Your score and leaderboard rank are up to
                        date: %s/
                        """.formatted(n, n == 1 ? "" : "s", params.path("leetcodeUsername").asString("?"), base()));
            }
            case LECTURE_READY -> message(type, user, "Lecture ready: " + params.path("title").asString(), hello + """
                The lecture "%s" (id %d) is indexed in %d passages and can answer questions now.
                """.formatted(params.path("title").asString(), params.path("lectureId").asLong(),
                params.path("chunks").asInt()));
            case LECTURE_FAILED -> message(type, user, "Lecture could not be indexed: " + params.path("title").asString(),
                hello + """
                    Indexing the lecture "%s" (id %d) failed after every retry:

                      %s

                    %s The failed job can be retried under Admin, Jobs.
                    """.formatted(params.path("title").asString(), params.path("lectureId").asLong(),
                    params.path("error").asString("unknown error"), params.path("reindex").asBoolean()
                        ? "The lecture keeps answering from its previous index."
                        : "The lecture cannot answer questions until it is indexed."));
            case STREAK_REMINDER -> streakReminder(type, user, hello);
            case WEEKLY_DIGEST -> digest(type, user, hello);
            case AI_BUDGET_REACHED -> new Skip("in-app only");
            case REVIEW_DUE -> reviewDue(type, user, hello);
            case ASSIGNMENT_CREATED -> message(type, user, "New assignment in " + params.path("cohort").asString(),
                hello + """
                    The cohort "%s" has a new assignment, "%s": %d problem(s), due %s.
                    See it at %s/
                    """.formatted(params.path("cohort").asString(), params.path("title").asString(),
                    params.path("problems").asInt(), when(user, params.path("dueAt").asString(null)), base()));
            case ASSIGNMENT_DUE_SOON -> message(type, user, "Due soon: " + params.path("title").asString(), hello + """
                The assignment "%s" in "%s" is due %s, and %d of its problems are still unsolved.
                See it at %s/
                """.formatted(params.path("title").asString(), params.path("cohort").asString(),
                when(user, params.path("dueAt").asString(null)), params.path("remaining").asInt(), base()));
        };
    }

    private Outcome streakReminder(NotificationType type, AppUser user, String hello) {
        ZoneId zone = zones.of(user.getId());
        LocalDate today = LocalDate.now(clock.withZone(zone));
        if (solvedBetween(user.getId(), today.atStartOfDay(zone).toInstant(),
                today.plusDays(1).atStartOfDay(zone).toInstant()) > 0) {
            return new Skip("already solved today");
        }
        Report report = reports.forUser(user.getId());
        int streak = report.streaks().current();
        if (streak == 0) {
            return new Skip("no streak to keep");
        }
        String next = report.nextProblems().isEmpty() ? ""
            : "\nA suggestion: %s (%s).\n".formatted(report.nextProblems().get(0).title(),
                report.nextProblems().get(0).difficulty().name().toLowerCase(Locale.ROOT));
        return message(type, user, "Keep your %d-day streak going".formatted(streak), hello + """
            You have solved something %d day%s in a row. Solve one problem before midnight (%s) to keep the streak.
            %s
            Record it at %s/ or sync from LeetCode.
            """.formatted(streak, streak == 1 ? "" : "s", zone.getId(), next, base()));
    }

    private Outcome reviewDue(NotificationType type, AppUser user, String hello) {
        java.util.List<com.abhi.dsaledger.review.ReviewService.Due> due = reviews.due(user.getId(), 5);
        if (due.isEmpty()) {
            return new Skip("nothing due");
        }
        int total = reviews.dueCount(user.getId());
        StringBuilder body = new StringBuilder(hello).append("%d solved problem%s due for review today:%n%n"
            .formatted(total, total == 1 ? " is" : "s are"));
        due.forEach(d -> body.append("  - %s (%s)%n".formatted(d.title(), d.difficulty().toLowerCase(Locale.ROOT))));
        body.append("%nReview one, then rate how well you remembered it: %s/%n".formatted(base()));
        return message(type, user, "%d problem%s to review today".formatted(total, total == 1 ? "" : "s"),
            body.toString());
    }

    private Outcome digest(NotificationType type, AppUser user, String hello) {
        ZoneId zone = zones.of(user.getId());
        LocalDate today = LocalDate.now(clock.withZone(zone));
        LocalDate from = today.minusDays(7);
        // The seven days before today, as the dates in the email say; today's solves count next week.
        int thisWeek = solvedBetween(user.getId(), from.atStartOfDay(zone).toInstant(),
            today.atStartOfDay(zone).toInstant());
        Report report = reports.forUser(user.getId());
        LeaderboardService.MyRank rank = leaderboard.myRank(user.getId());
        StringBuilder body = new StringBuilder(hello);
        body.append("Your week on DSA Ledger (%s to %s):%n%n".formatted(DAY.format(from), DAY.format(today.minusDays(1))));
        body.append("  Solved this week: %d%n".formatted(thisWeek));
        body.append("  Solved in total:  %d of %d (%s)%n".formatted(report.solved(), report.catalogSize(),
            report.byDifficulty().entrySet().stream()
                .map(e -> e.getKey().name().toLowerCase(Locale.ROOT) + " " + e.getValue().solved() + "/"
                    + e.getValue().total())
                .collect(Collectors.joining(", "))));
        body.append("  Streak:           %d day%s (longest %d)%n".formatted(report.streaks().current(),
            report.streaks().current() == 1 ? "" : "s", report.streaks().longest()));
        body.append("  Score:            %d%s%n".formatted(report.score(),
            rank.rank() == null ? "" : ", rank %d of %d".formatted(rank.rank(), rank.ranked())));
        if (!report.weakestTopics().isEmpty()) {
            body.append("  Weakest topics:   %s%n".formatted(String.join(", ", report.weakestTopics())));
        }
        if (!report.nextProblems().isEmpty()) {
            body.append("%nWorth trying next:%n");
            report.nextProblems().stream().limit(3).forEach(p -> body.append("  - %s (%s)%n".formatted(p.title(),
                p.difficulty().name().toLowerCase(Locale.ROOT))));
        }
        body.append("%nSee everything at %s/%n".formatted(base()));
        String subject = thisWeek == 0 ? "Your DSA Ledger week: no solves yet, here is where to start"
            : "Your DSA Ledger week: %d solve%s".formatted(thisWeek, thisWeek == 1 ? "" : "s");
        return message(type, user, subject, body.toString());
    }

    /** Adds the footer, and for kinds that can be turned off, an unsubscribe link and one-click headers. */
    private String issue(long notificationId, AppUser user, AccountTokens.Purpose purpose, @Nullable String email,
                         java.time.Duration ttl) {
        String to = java.util.Objects.requireNonNull(email, "the user has no email address");
        return notificationId > 0
            ? tokens.issueFor(notificationId, user.getId(), purpose, to, ttl)
            : tokens.issue(user.getId(), purpose, to, ttl);
    }

    private Message message(NotificationType type, AppUser user, String subject, String body) {
        StringBuilder text = new StringBuilder(body.stripTrailing()).append("\n\n-- \n");
        Map<String, String> headers = new LinkedHashMap<>();
        if (type.required()) {
            text.append("This is an account or security message; it is always sent.\n");
        } else {
            preferences.unsubscribeToken(user.getId(), type).ifPresent(token -> {
                text.append("Stop these emails (").append(type.description().toLowerCase(Locale.ROOT)).append("): ")
                    .append(base()).append("/#unsubscribe=").append(token).append('\n');
                headers.put("List-Unsubscribe", "<" + base() + "/api/notifications/unsubscribe?token=" + token + ">");
                headers.put("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
            });
        }
        text.append("Choose which emails you get: ").append(base()).append("/#notifications\n");
        // Subjects can carry user-supplied text (a lecture title): no line breaks or other control characters.
        return new Message(subject.replaceAll("\\p{Cntrl}", " ").strip(), text.toString(), headers);
    }

    private int solvedBetween(long userId, Instant from, Instant until) {
        return jdbc.sql("SELECT count(*) FROM solved_problem WHERE user_id = ? AND solved_at >= ? AND solved_at < ?")
            .param(userId).param(Timestamp.from(from)).param(Timestamp.from(until)).query(Integer.class).single();
    }

    private String when(AppUser user, String at) {
        Instant instant;
        try {
            instant = at == null ? Instant.now() : Instant.parse(at);
        } catch (RuntimeException e) {
            instant = Instant.now();
        }
        return WHEN.format(ZonedDateTime.ofInstant(instant, zones.of(user.getId())));
    }

    private String base() {
        return account.appBaseUrl().replaceAll("/+$", "");
    }

    static String lockFor(long seconds) {
        if (seconds < 60) {
            return seconds + " seconds";
        }
        long minutes = (seconds + 59) / 60;
        return minutes + (minutes == 1 ? " minute" : " minutes");
    }

    static String human(Duration d) {
        long n = d.toHours() >= 1 ? d.toHours() : d.toMinutes();
        String unit = d.toHours() >= 1 ? "hour" : "minute";
        return n + " " + unit + (n == 1 ? "" : "s");
    }

    /** "a***@example.com": enough for the owner to recognise, not enough to harvest. */
    static String mask(String address) {
        int at = address == null ? -1 : address.indexOf('@');
        if (at < 1) {
            return "a new address";
        }
        return address.charAt(0) + "***" + address.substring(at);
    }
}
