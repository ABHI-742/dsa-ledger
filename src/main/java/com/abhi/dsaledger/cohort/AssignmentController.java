package com.abhi.dsaledger.cohort;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.notify.Notifications;
import com.abhi.dsaledger.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Cohort assignments: problems to solve by a deadline. The owner sets them and sees everyone's progress; members
 * see their own. Done means solved, by hand or through a LeetCode sync, before or after the assignment was set.
 * Every route answers 404 to non-members, as the cohort's other routes do.
 */
@RestController
@Validated
public class AssignmentController {

    public record NewAssignment(@NotBlank @Size(max = 120) String title, @NotNull @Future Instant dueAt,
                                @NotNull @Size(min = 1, max = 50)
                                List<@NotBlank @Pattern(regexp = "[a-z0-9-]{1,100}") String> problems) {
    }

    public record Assignment(long id, String title, Instant dueAt, int problems, int solved, boolean done,
                             List<String> slugs) {
    }

    public record MemberProgress(String username, int solved, int problems, boolean done) {
    }

    private final JdbcClient jdbc;
    private final CohortRepository cohorts;
    private final Notifications notifications;

    public AssignmentController(JdbcClient jdbc, CohortRepository cohorts, Notifications notifications) {
        this.jdbc = jdbc;
        this.cohorts = cohorts;
        this.notifications = notifications;
    }

    @PostMapping("/api/cohorts/{id}/assignments")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Assignment create(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                             @Valid @RequestBody NewAssignment req) {
        long me = CurrentUser.id(jwt);
        Cohort cohort = owned(id, me);
        Set<String> slugs = new LinkedHashSet<>(req.problems());
        List<Long> problemIds = jdbc.sql("SELECT id FROM problem WHERE slug = ANY (?)")
            .param((Object) slugs.toArray(String[]::new)).query(Long.class).list();
        if (problemIds.size() != slugs.size()) {
            throw ApiException.badRequest("unknown problem in the list");
        }
        long aid = jdbc.sql("""
            INSERT INTO cohort_assignment (cohort_id, title, due_at, created_by) VALUES (?, ?, ?, ?) RETURNING id
            """).param(id).param(req.title().trim()).param(Timestamp.from(req.dueAt())).param(me).query(Long.class).single();
        problemIds.forEach(p -> jdbc.sql("INSERT INTO cohort_assignment_problem (assignment_id, problem_id) VALUES (?, ?)")
            .param(aid).param(p).update());
        for (Long member : jdbc.sql("SELECT user_id FROM cohort_member WHERE cohort_id = ? AND user_id <> ?").param(id)
            .param(me).query(Long.class).list()) {
            notifications.queue(member, NotificationType.ASSIGNMENT_CREATED, Map.of("cohort", cohort.getName(),
                    "title", req.title().trim(), "dueAt", req.dueAt().toString(), "problems", slugs.size()),
                Notifications.Key.once("assignment-created:" + aid + ":" + member));
        }
        return list(id, me).stream().filter(a -> a.id() == aid).findFirst().orElseThrow();
    }

    /** The cohort's assignments, soonest deadline first, with the caller's own progress on each. */
    @GetMapping("/api/cohorts/{id}/assignments")
    @Transactional(readOnly = true)
    public List<Assignment> list(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        long me = CurrentUser.id(jwt);
        if (!cohorts.isMember(id, me)) {
            throw ApiException.notFound("cohort");
        }
        return list(id, me);
    }

    /** Every member's progress on one assignment: the owner only. */
    @GetMapping("/api/cohorts/{id}/assignments/{aid}/progress")
    @Transactional(readOnly = true)
    public List<MemberProgress> progress(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                         @PathVariable long aid) {
        owned(id, CurrentUser.id(jwt));
        assignmentOf(id, aid);
        return jdbc.sql("""
            SELECT u.username, count(s.problem_id), count(*)
            FROM cohort_member m
            JOIN app_user u ON u.id = m.user_id
            JOIN cohort_assignment_problem p ON p.assignment_id = ?
            LEFT JOIN solved_problem s ON s.user_id = m.user_id AND s.problem_id = p.problem_id
            WHERE m.cohort_id = ?
            GROUP BY u.username ORDER BY count(s.problem_id) DESC, u.username
            """).param(aid).param(id).query((rs, i) -> new MemberProgress(rs.getString(1), rs.getInt(2), rs.getInt(3),
                rs.getInt(2) == rs.getInt(3))).list();
    }

    @DeleteMapping("/api/cohorts/{id}/assignments/{aid}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long id, @PathVariable long aid) {
        owned(id, CurrentUser.id(jwt));
        assignmentOf(id, aid);
        jdbc.sql("DELETE FROM cohort_assignment WHERE id = ?").param(aid).update();
    }

    private List<Assignment> list(long cohortId, long userId) {
        return jdbc.sql("""
            SELECT a.id, a.title, a.due_at, count(p.problem_id), count(s.problem_id),
                   array_agg(pr.slug ORDER BY pr.slug)
            FROM cohort_assignment a
            JOIN cohort_assignment_problem p ON p.assignment_id = a.id
            JOIN problem pr ON pr.id = p.problem_id
            LEFT JOIN solved_problem s ON s.user_id = ? AND s.problem_id = p.problem_id
            WHERE a.cohort_id = ?
            GROUP BY a.id ORDER BY a.due_at, a.id
            """).param(userId).param(cohortId).query((rs, i) -> new Assignment(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toInstant(),
                rs.getInt(4), rs.getInt(5), rs.getInt(4) == rs.getInt(5),
                List.of((String[]) rs.getArray(6).getArray()))).list();
    }

    /** The cohort if the caller owns it; 404 otherwise (non-members cannot tell it exists). */
    private Cohort owned(long cohortId, long userId) {
        return cohorts.findById(cohortId).filter(c -> c.getOwnerId() != null && c.getOwnerId() == userId)
            .orElseThrow(() -> ApiException.notFound("cohort"));
    }

    private void assignmentOf(long cohortId, long aid) {
        int n = jdbc.sql("SELECT count(*) FROM cohort_assignment WHERE id = ? AND cohort_id = ?").param(aid)
            .param(cohortId).query(Integer.class).single();
        if (n == 0) {
            throw ApiException.notFound("assignment");
        }
    }
}
