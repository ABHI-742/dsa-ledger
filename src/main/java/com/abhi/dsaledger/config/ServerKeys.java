package com.abhi.dsaledger.config;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

/**
 * Keys derived from the active JWT signing key, which only the app holds and every replica shares, for MACs that
 * need no secret of their own (cached session state, links that must come out the same when an email is re-sent).
 * Each use passes its own label, so one derived key never serves two purposes. Rotating the signing key changes
 * them all, which only costs a cache miss or a newly issued link.
 */
@Component
public class ServerKeys {

    private final byte[] root;

    @org.springframework.beans.factory.annotation.Autowired
    public ServerKeys(JwtKeys keys) {
        this.root = derive(keys.active().toJSONString());
    }

    private static byte[] derive(String material) {
        try {
            return MessageDigest.getInstance("SHA-256")
                .digest(("dsaledger-server-keys\n" + material).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** HMAC-SHA256 of {@code data} under the key for {@code label}, base64url without padding (43 characters). */
    public String mac(String label, String data) {
        try {
            Mac labelKey = Mac.getInstance("HmacSHA256");
            labelKey.init(new SecretKeySpec(root, "HmacSHA256"));
            byte[] derived = labelKey.doFinal(label.getBytes(StandardCharsets.UTF_8));
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(derived, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(hmac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
