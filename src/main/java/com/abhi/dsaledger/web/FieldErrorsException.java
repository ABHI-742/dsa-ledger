package com.abhi.dsaledger.web;

import java.util.List;
import java.util.Map;

/**
 * Validation that needs more than the request body (the stored password, the username), reported in the same
 * shape as Bean Validation failures: 400 "Validation failed" with an {@code errors} list of field and message.
 */
public class FieldErrorsException extends RuntimeException {

    private final List<Map<String, String>> errors;

    public FieldErrorsException(String field, List<String> messages) {
        super(field + " " + String.join("; ", messages));
        this.errors = messages.stream().map(m -> Map.of("field", field, "message", m)).toList();
    }

    public List<Map<String, String>> errors() {
        return errors;
    }
}
