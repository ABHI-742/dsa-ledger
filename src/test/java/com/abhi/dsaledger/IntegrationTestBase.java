package com.abhi.dsaledger;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.jobs.JobQueue;
import com.abhi.dsaledger.jobs.JobWorker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import com.abhi.dsaledger.mail.Mailer;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Real PostgreSQL with pgvector and Redis in Docker, shared by every integration test class (started once per JVM).
 * Flyway runs the real migrations, including the seed catalog.
 */
// Every test registers users from 127.0.0.1, so limits are lifted here (not in @DynamicPropertySource,
// which would outrank RateLimitIntegrationTest's own @TestPropertySource).
@SpringBootTest(properties = {
    "dsaledger.rate-limit.auth-per-minute=100000", "dsaledger.rate-limit.auth-burst=100000",
    "dsaledger.rate-limit.ask-per-minute=100000", "dsaledger.rate-limit.ask-burst=100000",
    "dsaledger.rate-limit.refresh-per-minute=100000", "dsaledger.rate-limit.refresh-burst=100000",
    "dsaledger.rate-limit.write-per-minute=100000", "dsaledger.rate-limit.write-burst=100000",
    "dsaledger.rate-limit.bad-token-per-minute=100000", "dsaledger.rate-limit.bad-token-burst=100000",
    // Route limits off in tests; RateLimitIntegrationTest turns them on with its own.
    "dsaledger.rate-limit.routes-enabled=false",
    // bcrypt's minimum cost keeps the hundreds of test sign-ups fast; production uses 12
    "dsaledger.password.bcrypt-strength=4", "dsaledger.password.allow-low-cost=true",
    // Never call Have I Been Pwned from tests; BreachedPasswordsTest covers the client against a mock server.
    "dsaledger.password.breach-check=off",
    // A signing key generated per test context (production loads JWT_SIGNING_KEYS).
    "dsaledger.jwt.allow-generated-key=true",
    // The suite logs the admin in directly; AdminProtectionIntegrationTest covers the forced change.
    "dsaledger.admin.require-password-change=false",
    // The mocked LeetCode client has no profiles; LeetCodeOwnershipIntegrationTest turns the check back on.
    "dsaledger.leetcode.require-ownership=false",
    // No cron tasks (purges) firing inside the cached test contexts; tests call them directly.
    "dsaledger.scheduling.enabled=false"})
@Import(IntegrationTestBase.CapturedMail.class)
@AutoConfigureMockMvc
@AutoConfigureObservability // tests turn metrics export off by default; /actuator/prometheus is part of the contract
public abstract class IntegrationTestBase {

    // Spring caches up to 32 test contexts, each with its own pool: the default 100 connections run out.
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
        DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
        .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=400");

    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
        .withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    protected static final String ADMIN = "admin";
    protected static final String ADMIN_PASSWORD = "orchard-lamp-meadow-91";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        // Cached contexts that sit idle give their connections back.
        r.add("spring.datasource.hikari.minimum-idle", () -> 1);
        r.add("spring.datasource.hikari.idle-timeout", () -> 10_000);
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        r.add("dsaledger.admin.username", () -> ADMIN);
        r.add("dsaledger.admin.password", () -> ADMIN_PASSWORD);
        // The general suite uses the model-free embedder; tests that need MiniLM opt in on their own.
        r.add("dsaledger.embedding.provider", () -> "hashing");
        r.add("dsaledger.rag.reranker", () -> "none");
        // No background poller: each Spring test context has its own worker, and several contexts share this
        // database, so a poller in one could take another's jobs. Tests run their jobs with awaitJob instead.
        r.add("dsaledger.jobs.enabled", () -> "false");
        r.add("dsaledger.jobs.max-attempts", () -> "3");
        // Tests run the reminder and digest checks themselves, at a chosen moment.
        r.add("dsaledger.notifications.schedules-enabled", () -> "false");
        r.add("dsaledger.jobs.backoff-base", () -> "PT0.05S");
        r.add("dsaledger.jobs.backoff-max", () -> "PT0.1S");
    }

    /** One email the app sent. */
    public record Mail(String to, String subject, String body, java.util.Map<String, String> headers) {
    }

    /** Replaces real sending: every message is kept here for tests to read (filter by recipient). */
    @TestConfiguration
    static class CapturedMail {
        @Bean
        @Primary
        java.time.Clock testClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        Mailer capturingMailer() {
            return email -> {
                if (FAIL_MAIL) {
                    throw new org.springframework.mail.MailSendException("mail server unavailable (test)");
                }
                SENT.add(new Mail(email.to(), email.subject(), email.body(), email.headers()));
            };
        }
    }

    protected static final java.util.List<Mail> SENT = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** The app's clock: real time unless a test pins it. Reset after every test, as is the mail switch. */
    protected static final MutableClock CLOCK = new MutableClock();

    @org.junit.jupiter.api.AfterEach
    void resetSharedTestState() {
        CLOCK.reset();
        FAIL_MAIL = false;
        SENT.clear(); // tests read their own unique addresses, but the list need not grow for the whole run
    }

    /** While true, every send fails as if the mail server were down. Reset it in a finally block. */
    protected static volatile boolean FAIL_MAIL;

    protected static java.util.List<Mail> mailTo(String address) {
        return SENT.stream().filter(m -> m.to().equalsIgnoreCase(address)).toList();
    }

    /** Runs every queued email in this context (the poller is off in tests). */
    protected void sendQueuedEmails() throws InterruptedException {
        for (Long id : jdbcForJobs.queryForList(
            "SELECT id FROM job WHERE type IN ('notification', 'account-email') AND status = 'QUEUED' ORDER BY id",
            Long.class)) {
            awaitJob(id);
        }
    }

    @Autowired
    protected org.springframework.jdbc.core.JdbcTemplate jdbcForJobs;

    @Autowired
    protected JobWorker jobWorker;

    @Autowired
    protected JobQueue jobQueue;

    /**
     * Runs job {@code id} (and only it: other classes' jobs share this database) until it is DONE or DEAD, retries
     * included, and returns it.
     */
    protected Job awaitJob(long id) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            jobWorker.runOne(id);
            Job job = jobQueue.find(id).orElseThrow();
            if (job.status().equals("DONE") || job.status().equals("DEAD")) {
                return job;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("job " + id + " did not finish: " + jobQueue.find(id));
    }

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected ObjectMapper json;

    /** Registers a fresh user (unique name, so tests do not collide) and returns a bearer token. */
    protected String newUser(String prefix) throws Exception {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode body = body(mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("username", name, "password", "quiet-river-stone-42"))))
            .andExpect(status().isCreated()));
        return body.get("token").asText();
    }

    protected String adminToken() throws Exception {
        JsonNode body = body(mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("username", ADMIN, "password", ADMIN_PASSWORD))))
            .andExpect(status().isOk()));
        return body.get("token").asText();
    }

    protected static MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder req, String token) {
        return req.header("Authorization", "Bearer " + token);
    }

    protected MockHttpServletRequestBuilder jsonBody(MockHttpServletRequestBuilder req, Object body) throws Exception {
        return req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
    }

    protected JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }

    protected static String usernameOf(String token) {
        String payload = token.split("\\.")[1];
        String decoded = new String(java.util.Base64.getUrlDecoder().decode(payload));
        return decoded.replaceAll(".*\"username\":\"([^\"]+)\".*", "$1");
    }
}
