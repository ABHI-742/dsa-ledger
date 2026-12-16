package com.abhi.dsaledger.jobs;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import com.abhi.dsaledger.user.Permission;
import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class JobController {

    private final JobQueue queue;
    private final SecurityAudit audit;

    public JobController(JobQueue queue, SecurityAudit audit) {
        this.queue = queue;
        this.audit = audit;
    }

    /**
     * A job's status and result. Users see their own jobs; staff with {@code jobs:read} see all. Others get 404,
     * not 403. The permission comes from the user's current role, not from the token.
     */
    @GetMapping("/api/jobs/{id}")
    public Job get(@PathVariable long id, @AuthenticationPrincipal Jwt jwt, Authentication auth) {
        Job job = queue.find(id).orElseThrow(() -> ApiException.notFound("job"));
        boolean seesAll = auth.getAuthorities().stream()
            .anyMatch(a -> Permission.JOBS_READ.authority().equals(a.getAuthority()));
        if (!seesAll && (job.ownerId() == null || job.ownerId() != CurrentUser.id(jwt))) {
            throw ApiException.notFound("job");
        }
        return job;
    }

    @GetMapping("/api/admin/jobs")
    @PreAuthorize("hasAuthority('jobs:read')")
    public List<Job> list(@RequestParam(defaultValue = "DEAD")
                          @Pattern(regexp = "(?i)QUEUED|RUNNING|DONE|DEAD", message = "must be QUEUED, RUNNING, DONE or DEAD")
                          String status,
                          @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
                          @RequestParam(required = false) @Min(1) Long before) {
        return queue.list(status.toUpperCase(), before, limit);
    }

    @GetMapping("/api/admin/jobs/stats")
    @PreAuthorize("hasAuthority('jobs:read')")
    public Map<String, Long> stats() {
        return queue.countsByStatus();
    }

    /** Puts a DEAD job back in the queue with a fresh set of attempts (after fixing what killed it). */
    @PostMapping("/api/admin/jobs/{id}/retry")
    @PreAuthorize("hasAuthority('jobs:manage')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job retry(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        if (!queue.requeue(id)) {
            queue.find(id).orElseThrow(() -> ApiException.notFound("job"));
            throw ApiException.conflict("only DEAD jobs can be retried");
        }
        audit.recordStaffAction(SecurityEventType.JOB_RETRIED, jwt, Map.of("job", id));
        return queue.find(id).orElseThrow();
    }
}
