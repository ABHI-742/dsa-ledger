package com.abhi.dsaledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.resilience.annotation.EnableResilientMethods;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
// Spring 7's @ConcurrencyLimit and @Retryable on bean methods (the LLM client's concurrency cap).
@EnableResilientMethods
public class DsaLedgerApplication {

    public static void main(String[] args) {
        if (args.length == 1 && args[0].equals("generate-signing-key")) {
            // Prints a new JWK Set (one 3072-bit RSA key, private part included) for JWT_SIGNING_KEYS; starts nothing.
            System.out.println(com.abhi.dsaledger.config.JwtKeys.newKeySetJson());
            return;
        }
        if (args.length == 1 && args[0].equals("migrate")) {
            // Applies pending Flyway migrations and exits; deploy/k8s/migrate-job.yaml runs it before each rollout,
            // so a slow migration never races a serving pod's startup probe. Same DB_* variables as the app.
            String url = env("DB_URL", "jdbc:postgresql://localhost:5432/dsaledger");
            var result = org.flywaydb.core.Flyway.configure()
                .dataSource(url, env("DB_USER", "dsaledger"), env("DB_PASSWORD", "dsaledger"))
                .locations("classpath:db/migration")
                // Waiting behind a long transaction would block every query queued behind the migration's lock.
                .initSql("SET lock_timeout = '" + env("MIGRATION_LOCK_TIMEOUT", "10s").replace("'", "") + "'")
                .load()
                .migrate();
            System.out.println("Applied " + result.migrationsExecuted + " migration(s); schema at "
                + result.targetSchemaVersion);
            return;
        }
        SpringApplication.run(DsaLedgerApplication.class, args);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
