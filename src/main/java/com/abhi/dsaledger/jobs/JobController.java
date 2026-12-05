package com.abhi.dsaledger.jobs;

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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class JobController {

    private final JobQueue queue;

    public JobController(JobQueue queue) {
        this.queue = queue;
    }

    /** A job's status and result. Users see their own jobs; admins see all. Others get 404, not 403. */
    @GetMapping("/api/jobs/{id}")
    public Job get(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        Job job = queue.find(id).orElseThrow(() -> ApiException.notFound("job"));
        boolean admin = "ADMIN".equals(jwt.getClaimAsString("role"));
        if (!admin && (job.ownerId() == null || job.ownerId() != CurrentUser.id(jwt))) {
            throw ApiException.notFound("job");
        }
        return job;
    }

    @GetMapping("/api/admin/jobs")
    public List<Job> list(@RequestParam(defaultValue = "DEAD") String status,
                          @RequestParam(defaultValue = "50") int limit) {
        String s = status.toUpperCase();
        if (!List.of("QUEUED", "RUNNING", "DONE", "DEAD").contains(s)) {
            throw ApiException.badRequest("status must be QUEUED, RUNNING, DONE or DEAD");
        }
        return queue.list(s, Math.max(1, Math.min(limit, 200)));
    }

    @GetMapping("/api/admin/jobs/stats")
    public Map<String, Long> stats() {
        return queue.countsByStatus();
    }

    /** Puts a DEAD job back in the queue with a fresh set of attempts (after fixing what killed it). */
    @PostMapping("/api/admin/jobs/{id}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Job retry(@PathVariable long id) {
        if (!queue.requeue(id)) {
            throw ApiException.conflict("only DEAD jobs can be retried");
        }
        return queue.find(id).orElseThrow();
    }
}
