package com.abhi.dsaledger.auth;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.service.annotation.HttpExchange;

/**
 * Have I Been Pwned's k-anonymity range API: only the first 5 hex characters of the SHA-1 are sent. Padding hides
 * the true number of matches from anyone watching response sizes.
 */
interface PwnedPasswordsApi {

    @HttpExchange(method = "GET", url = "/range/{prefix}", headers = "Add-Padding=true")
    String range(@PathVariable String prefix);
}
