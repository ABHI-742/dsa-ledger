package com.abhi.dsaledger.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

class PasswordConfigTest {

    private static final String PW = "quiet-river-stone-42";

    @Test
    void newHashesCarryTheirAlgorithm() {
        PasswordEncoder bcrypt = PasswordConfig.create("bcrypt", 4);
        String hash = bcrypt.encode(PW);
        assertThat(hash).startsWith("{bcrypt}$2a$04$");
        assertThat(bcrypt.matches(PW, hash)).isTrue();
        assertThat(bcrypt.matches("wrong", hash)).isFalse();
        assertThat(bcrypt.upgradeEncoding(hash)).isFalse();
    }

    @Test
    void switchingAlgorithmKeepsOldHashesWorkingAndFlagsThemForUpgrade() {
        String oldHash = PasswordConfig.create("bcrypt", 4).encode(PW);
        PasswordEncoder argon2 = PasswordConfig.create("argon2", 4);

        assertThat(argon2.matches(PW, oldHash)).as("bcrypt hash still verifies").isTrue();
        assertThat(argon2.upgradeEncoding(oldHash)).as("and should be re-hashed").isTrue();
        String newHash = argon2.encode(PW);
        assertThat(newHash).startsWith("{argon2}$argon2id$");
        assertThat(argon2.matches(PW, newHash)).isTrue();
        assertThat(newHash.length()).as("fits the column").isLessThanOrEqualTo(255);

        PasswordEncoder pbkdf2 = PasswordConfig.create("pbkdf2", 4);
        assertThat(pbkdf2.matches(PW, newHash)).isTrue();
        assertThat(pbkdf2.encode(PW)).startsWith("{pbkdf2}");
        assertThat(PasswordConfig.create("scrypt", 4).encode(PW)).startsWith("{scrypt}");
    }

    @Test
    void workFactorsFollowOwasp() {
        String argon = PasswordConfig.create("argon2", 4).encode(PW);
        assertThat(argon).startsWith("{argon2}$argon2id$v=19$m=19456,t=2,p=1$");
        // A hash made with Spring's older, lighter Argon2 defaults (16 MiB) is flagged for re-hashing.
        String lighter = "{argon2}" + org.springframework.security.crypto.argon2.Argon2PasswordEncoder
            .defaultsForSpringSecurity_v5_8().encode(PW);
        assertThat(PasswordConfig.create("argon2", 4).upgradeEncoding(lighter)).isTrue();
        assertThat(PasswordConfig.create("argon2", 4).matches(PW, lighter)).isTrue();
    }

    @Test
    void aLowBcryptCostIsRefusedOutsideTests() {
        DsaLedgerProperties props = new DsaLedgerProperties(null, null, null, null, null, null, null, null,
            new DsaLedgerProperties.Password("bcrypt", 8, 10, null, "off", null, null), null, null, null, null, null, null, null);
        assertThatThrownBy(() -> new PasswordConfig().passwordEncoder(props, new MockEnvironment()))
            .hasMessageContaining("bcrypt-strength must be at least 10");
        assertThat(new PasswordConfig().passwordEncoder(props,
            new MockEnvironment().withProperty("dsaledger.password.allow-low-cost", "true"))).isNotNull();
    }

    @Test
    void raisingTheBcryptCostFlagsWeakerHashes() {
        String cost4 = PasswordConfig.create("bcrypt", 4).encode(PW);
        PasswordEncoder cost5 = PasswordConfig.create("bcrypt", 5);
        assertThat(cost5.matches(PW, cost4)).isTrue();
        assertThat(cost5.upgradeEncoding(cost4)).isTrue();
    }

    @Test
    void hashesFromBeforePrefixesStillVerifyAndAreFlagged() {
        String legacy = new BCryptPasswordEncoder(4).encode(PW); // "$2a$04$...", no {id}
        PasswordEncoder current = PasswordConfig.create("bcrypt", 4);
        assertThat(current.matches(PW, legacy)).isTrue();
        assertThat(current.upgradeEncoding(legacy)).isTrue();
    }

    @Test
    void legacyAlgorithmsAreRefused() {
        assertThat(PasswordConfig.create("bcrypt", 4).matches(PW, "{noop}" + PW)).isFalse();
        assertThatThrownBy(() -> PasswordConfig.create("md5", 4)).hasMessageContaining("must be one of");
    }
}
