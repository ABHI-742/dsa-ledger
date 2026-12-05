package com.abhi.dsaledger.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;

class PasswordPolicyTest {

    private final PasswordPolicy policy = new PasswordPolicy(10);

    @Test
    void acceptsLongPassphrasesWithoutCompositionRules() {
        assertThat(policy.check("quiet river stone", "maya")).isEmpty();
        assertThat(policy.check("correct-horse-42", "maya")).isEmpty();
        assertThat(policy.check("ünïcødé-wörds", "maya")).isEmpty();
    }

    @Test
    void enforcesLengthInCharactersAndBcryptsByteLimit() {
        assertThat(policy.check("short-pw", "maya")).containsExactly("must be at least 10 characters");
        assertThat(policy.check("a".repeat(5) + "b".repeat(68), "maya")).containsExactly("must be at most 72 bytes");
        // 24 three-byte characters = 72 bytes: allowed; 25 = 75 bytes: refused
        assertThat(policy.check("漢字".repeat(12), "maya")).isEmpty();
        assertThat(policy.check("漢字".repeat(12) + "字", "maya")).contains("must be at most 72 bytes");
    }

    @Test
    void refusesCommonPasswordsCaseInsensitively() {
        assertThat(policy.check("Password123", "maya")).containsExactly("is too common");
        assertThat(policy.check("QWERTYUIOP", "maya")).containsExactly("is too common");
    }

    @Test
    void refusesCommonWordsDressedUpWithDigitsSymbolsAndSwaps() {
        assertThat(policy.check("Dragon2024!!", "maya")).containsExactly("is too common");
        assertThat(policy.check("Summer@2025!", "maya")).containsExactly("is too common");
        assertThat(policy.check("P@ssw0rd#2024", "maya")).containsExactly("is too common");
        assertThat(policy.check("!!Lov3ly2024", "maya")).containsExactly("is too common");
        assertThat(policy.check("@dministrator1", "maya")).containsExactly("is too common");
        assertThat(policy.check("l3tme1n-2024", "maya")).as("1 read as i").containsExactly("is too common");
        assertThat(policy.check("App1e-2024!!", "maya")).as("1 read as l").containsExactly("is too common");
        // A common word inside a longer phrase is fine: only the whole password or its core is compared.
        assertThat(policy.check("dragon stone river", "maya")).isEmpty();
        assertThat(policy.check("monkey-wrench-42", "maya")).isEmpty();
    }

    @Test
    void theBlocklistCanBeReplacedByConfiguration() {
        PasswordPolicy custom = new PasswordPolicy(10, new ByteArrayResource(
            "# comment\nQuiet-River-Stone\n".getBytes(StandardCharsets.UTF_8)));
        assertThat(custom.blocklistSize()).isEqualTo(1);
        assertThat(custom.check("quiet-river-stone-42", "maya")).containsExactly("is too common");
        assertThat(custom.check("Password123", "maya")).as("the bundled list is replaced, not merged").isEmpty();
        assertThat(policy.blocklistSize()).isGreaterThan(250);
    }

    @Test
    void refusesPasswordsContainingTheUsernameOrOneRepeatedCharacter() {
        assertThat(policy.check("maya-is-great-2026", "Maya")).containsExactly("must not contain the username");
        assertThat(policy.check("zzzzzzzzzzzz", "maya")).containsExactly("must not be one repeated character");
        assertThat(policy.check("", "maya")).containsExactly("must not be empty");
    }
}
