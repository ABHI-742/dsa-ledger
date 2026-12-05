package com.abhi.dsaledger.auth;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Component;

/**
 * Password rules in the spirit of NIST SP 800-63B: length matters, composition rules ("one symbol, one digit")
 * do not, and passwords that attackers try first are refused. Concretely:
 * <ul>
 *   <li>at least {@code minLength} characters (counted as code points, so emoji and accents count once);</li>
 *   <li>at most 72 bytes in UTF-8, bcrypt's input limit (longer input would be rejected by the encoder);</li>
 *   <li>not on the blocklist of common passwords (case-insensitive), neither as a whole nor by its core: the
 *       password with leading and trailing digits and symbols removed and common character swaps undone, so
 *       {@code Dragon2024!!} and {@code P@ssw0rd#1} are caught by the entries {@code dragon} and {@code password};</li>
 *   <li>does not contain the username;</li>
 *   <li>has not appeared in a known data breach ({@link BreachedPasswords}, checked last and only when every
 *       local rule passes, so a weak password never costs a network call);</li>
 *   <li>not a single repeated character.</li>
 * </ul>
 * Every character is allowed, spaces included, so passphrases work.
 */
@Component
public class PasswordPolicy {

    public static final int MAX_BYTES = 72;

    static final String DEFAULT_BLOCKLIST = "classpath:common-passwords.txt";

    private final int minLength;
    private final Set<String> common;
    private final BreachedPasswords breaches;

    @Autowired
    public PasswordPolicy(DsaLedgerProperties props, ResourceLoader resources, BreachedPasswords breaches) {
        this(props.password().minLength(), resources.getResource(
            props.password().blocklist() == null ? DEFAULT_BLOCKLIST : props.password().blocklist()), breaches);
    }

    PasswordPolicy(int minLength) {
        this(minLength, new DefaultResourceLoader().getResource(DEFAULT_BLOCKLIST), BreachedPasswords.DISABLED);
    }

    PasswordPolicy(int minLength, Resource blocklist) {
        this(minLength, blocklist, BreachedPasswords.DISABLED);
    }

    PasswordPolicy(int minLength, Resource blocklist, BreachedPasswords breaches) {
        this.minLength = minLength;
        this.common = load(blocklist);
        this.breaches = breaches;
    }

    /** Entries loaded from the blocklist, for the startup log and tests. */
    public int blocklistSize() {
        return common.size();
    }

    /** Returns the broken rules, empty when the password is acceptable. */
    public List<String> check(String password, String username) {
        List<String> problems = new ArrayList<>();
        if (password == null || password.isEmpty()) {
            problems.add("must not be empty");
            return problems;
        }
        if (password.codePointCount(0, password.length()) < minLength) {
            problems.add("must be at least " + minLength + " characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            problems.add("must be at most " + MAX_BYTES + " bytes");
        }
        String lower = password.toLowerCase(Locale.ROOT);
        if (isCommon(lower)) {
            problems.add("is too common");
        }
        if (username != null && username.trim().length() >= 3
            && lower.contains(username.trim().toLowerCase(Locale.ROOT))) {
            problems.add("must not contain the username");
        }
        if (password.codePoints().distinct().count() == 1) {
            problems.add("must not be one repeated character");
        }
        if (problems.isEmpty() && breaches.timesSeen(password).orElse(0) > 0) {
            problems.add("has appeared in a data breach; choose another");
        }
        return problems;
    }

    private boolean isCommon(String lower) {
        if (common.contains(lower)) {
            return true;
        }
        String core = core(lower);
        if (core.length() < 3) {
            return false;
        }
        // '1' stands for both 'i' and 'l' in common swaps, so both readings are tried.
        return common.contains(core) || common.contains(unswap(core, 'i')) || common.contains(unswap(core, 'l'));
    }

    /** The password without leading and trailing characters that are neither letters nor swapped letters. */
    static String core(String lower) {
        int start = 0;
        int end = lower.length();
        while (start < end && !Character.isLetter(lower.charAt(start)) && !swappable(lower.charAt(start))) {
            start++;
        }
        while (end > start && !Character.isLetter(lower.charAt(end - 1))) {
            end--; // trailing digits are almost always a suffix ("2024", "123"), not a swapped letter
        }
        return lower.substring(start, end);
    }

    private static boolean swappable(char c) {
        return "@$0".indexOf(c) >= 0;
    }

    static String unswap(String s, char one) {
        StringBuilder out = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            out.append(switch (c) {
                case '@', '4' -> 'a';
                case '3' -> 'e';
                case '0' -> 'o';
                case '$', '5' -> 's';
                case '7', '+' -> 't';
                case '!', '|' -> 'i';
                case '1' -> one;
                default -> c;
            });
        }
        return out.toString();
    }

    private static Set<String> load(Resource blocklist) {
        Set<String> set = new HashSet<>();
        try (InputStream in = blocklist.getInputStream()) {
            new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines()
                .map(String::trim)
                .filter(l -> !l.isEmpty() && !l.startsWith("#"))
                .map(l -> l.toLowerCase(Locale.ROOT))
                .forEach(set::add);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read the password blocklist " + blocklist.getDescription(), e);
        }
        return set;
    }
}
