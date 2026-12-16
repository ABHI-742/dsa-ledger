package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.Permission;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** Roles map to permissions; every staff endpoint checks one; staff actions are audited. */
class RoleBasedAccessIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";
    private static final Pattern HAS_AUTHORITY = Pattern.compile("hasAuthority\\('([a-z:-]+)'\\)");

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    private record Account(long id, String username, String token) {
    }

    private Account register(String prefix) throws Exception {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode r = body(mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", name, "password", PW)))
            .andExpect(status().isCreated()));
        return new Account(sub(r.get("token").asString()), name, r.get("token").asString());
    }

    private Account withRole(String prefix, AppUser.Role role) throws Exception {
        Account a = register(prefix);
        mvc.perform(jsonBody(auth(put("/api/admin/users/" + a.id() + "/role"), adminToken()), Map.of("role", role)))
            .andExpect(status().isOk());
        // The role change ended the old access token; log in again for one that works.
        JsonNode r = body(mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", a.username(), "password", PW)))
            .andExpect(status().isOk()));
        return new Account(a.id(), a.username(), r.get("token").asString());
    }

    private long sub(String token) throws Exception {
        return json.readTree(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1])).get("sub").asLong();
    }

    private int statusOf(MockHttpServletRequestBuilder req, String token) throws Exception {
        return mvc.perform(auth(req, token)).andReturn().getResponse().getStatus();
    }

    @Test
    void rolesGrantExactlyTheirPermissions() {
        assertThat(AppUser.Role.USER.permissions()).isEmpty();
        assertThat(AppUser.Role.MODERATOR.permissions()).containsExactlyInAnyOrder(Permission.PROBLEMS_WRITE,
            Permission.LECTURES_WRITE, Permission.JOBS_READ, Permission.JOBS_MANAGE);
        assertThat(AppUser.Role.ADMIN.permissions()).containsExactlyInAnyOrder(Permission.values());
        assertThat(AppUser.Role.staff()).containsExactlyInAnyOrder("MODERATOR", "ADMIN");
        assertThat(AppUser.Role.MODERATOR.authorities()).extracting(Object::toString)
            .contains("ROLE_MODERATOR", "problems:write").doesNotContain("users:manage", "audit:read");
    }

    /** Deny by default: an admin endpoint without its own permission check fails this test. */
    @Test
    void everyAdminEndpointChecksAKnownPermission() {
        Set<String> known = java.util.Arrays.stream(Permission.values()).map(Permission::authority)
            .collect(java.util.stream.Collectors.toSet());
        int[] count = {0};
        mappings.getHandlerMethods().forEach((info, handler) -> {
            boolean admin = info.getPatternValues().stream().anyMatch(p -> p.startsWith("/api/admin"));
            if (!admin) {
                return;
            }
            count[0]++;
            PreAuthorize pre = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(), PreAuthorize.class);
            if (pre == null) {
                pre = AnnotatedElementUtils.findMergedAnnotation(handler.getBeanType(), PreAuthorize.class);
            }
            assertThat(pre).as("%s has no @PreAuthorize", info).isNotNull();
            Matcher m = HAS_AUTHORITY.matcher(pre.value());
            assertThat(m.matches()).as("%s: %s should be hasAuthority('<permission>')", info, pre.value()).isTrue();
            assertThat(known).as("%s checks an unknown permission", info).contains(m.group(1));
        });
        assertThat(count[0]).as("admin endpoints found").isGreaterThanOrEqualTo(10);
    }

    @Test
    void eachRoleReachesOnlyWhatItsPermissionsAllow() throws Exception {
        String user = register("plain").token();
        String mod = withRole("mod", AppUser.Role.MODERATOR).token();
        String admin = adminToken();
        long target = register("target").id();
        String slug = "rbac-" + UUID.randomUUID().toString().substring(0, 8);
        List<Map<String, Object>> problem = List.of(Map.of("slug", slug, "title", "RBAC check", "difficulty", "EASY",
            "topics", List.of("array")));

        record Case(String name, MockHttpServletRequestBuilder req, int user, int mod, int admin) {
        }
        // Each request is built fresh per caller, since a builder holds its own headers.
        java.util.function.Supplier<List<Case>> cases = () -> {
            try {
                return List.of(
                    new Case("job stats", get("/api/admin/jobs/stats"), 403, 200, 200),
                    new Case("dead jobs", get("/api/admin/jobs").param("status", "DEAD"), 403, 200, 200),
                    new Case("retry unknown job", post("/api/admin/jobs/999999999/retry"), 403, 404, 404),
                    new Case("reindex lectures", post("/api/admin/lectures/reindex"), 403, 202, 202),
                    new Case("delete unknown lecture", delete("/api/admin/lectures/999999999"), 403, 404, 404),
                    new Case("import problems", jsonBody(post("/api/admin/problems/import"), problem), 403, 200, 200),
                    new Case("change a role", jsonBody(put("/api/admin/users/" + target + "/role"),
                        Map.of("role", "USER")), 403, 403, 200),
                    new Case("audit log", get("/api/admin/security-events"), 403, 403, 200));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        for (int i = 0; i < cases.get().size(); i++) {
            Case c = cases.get().get(i);
            assertThat(statusOf(cases.get().get(i).req(), user)).as("user: " + c.name()).isEqualTo(c.user());
            assertThat(statusOf(cases.get().get(i).req(), mod)).as("moderator: " + c.name()).isEqualTo(c.mod());
            assertThat(statusOf(cases.get().get(i).req(), admin)).as("admin: " + c.name()).isEqualTo(c.admin());
        }
        // 403s from method checks are problem JSON like the rest.
        mvc.perform(auth(get("/api/admin/security-events"), mod)).andExpect(jsonPath("$.detail").value("not allowed"))
            .andExpect(jsonPath("$.requestId").isNotEmpty());
        assertThat(statusOf(delete("/api/admin/problems/" + slug), user)).isEqualTo(403);
        assertThat(statusOf(delete("/api/admin/problems/" + slug), mod)).isEqualTo(204);
    }

    @Test
    void staffSeeAnyJobWhileUsersSeeOnlyTheirOwn() throws Exception {
        Account mod = withRole("jobs", AppUser.Role.MODERATOR);
        JsonNode submitted = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), mod.token()),
            Map.of("title", "RBAC lecture", "topics", List.of("array"), "transcript", "Arrays store items in order.")))
            .andExpect(status().isAccepted()));
        String job = "/api/jobs/" + submitted.get("jobId").asLong();
        assertThat(statusOf(get(job), register("other").token())).isEqualTo(404);
        assertThat(statusOf(get(job), mod.token())).isEqualTo(200);
        assertThat(statusOf(get(job), adminToken())).isEqualTo(200);
    }

    @Test
    void staffActionsAreAuditedAgainstWhoDidThem() throws Exception {
        Account mod = withRole("audit", AppUser.Role.MODERATOR);
        String slug = "rbac-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(auth(post("/api/admin/problems/import"), mod.token()), List.of(Map.of("slug", slug,
            "title", "Audited", "difficulty", "MEDIUM", "topics", List.of("graph"))))).andExpect(status().isOk());
        mvc.perform(auth(delete("/api/admin/problems/" + slug), mod.token())).andExpect(status().isNoContent());
        mvc.perform(auth(post("/api/admin/jobs/999999999/retry"), mod.token())).andExpect(status().isNotFound());

        JsonNode events = body(mvc.perform(auth(get("/api/admin/security-events").param("userId", "" + mod.id()),
            adminToken())).andExpect(status().isOk()));
        List<String> types = new java.util.ArrayList<>();
        events.forEach(e -> types.add(e.get("type").asString()));
        assertThat(types).contains("PROBLEMS_IMPORTED", "PROBLEM_DELETED").doesNotContain("JOB_RETRIED");
        JsonNode deleted = null;
        for (JsonNode e : events) {
            if ("PROBLEM_DELETED".equals(e.get("type").asString())) {
                deleted = e;
            }
        }
        assertThat(deleted.get("username").asString()).isEqualTo(mod.username());
        assertThat(deleted.get("details").toString()).contains(slug);
        // The moderator sees their own staff actions in their account activity too.
        assertThat(body(mvc.perform(auth(get("/api/me/security-events"), mod.token()))).toString())
            .contains("PROBLEM_DELETED");
    }

    @Test
    void demotingAModeratorEndsTheirStaffAccessAtOnce() throws Exception {
        Account mod = withRole("demote", AppUser.Role.MODERATOR);
        assertThat(statusOf(get("/api/admin/jobs/stats"), mod.token())).isEqualTo(200);
        mvc.perform(jsonBody(auth(put("/api/admin/users/" + mod.id() + "/role"), adminToken()), Map.of("role", "USER")))
            .andExpect(status().isOk());
        assertThat(statusOf(get("/api/admin/jobs/stats"), mod.token())).isEqualTo(401);
    }

    @Test
    void theDatabaseRefusesUnknownRoles() throws Exception {
        long id = register("ck").id();
        assertThatThrownBy(() -> jdbc.update("UPDATE app_user SET role = 'ROOT' WHERE id = ?", id))
            .isInstanceOf(DataIntegrityViolationException.class);
        mvc.perform(jsonBody(auth(put("/api/admin/users/" + id + "/role"), adminToken()), Map.of("role", "ROOT")))
            .andExpect(status().isBadRequest());
    }
}
