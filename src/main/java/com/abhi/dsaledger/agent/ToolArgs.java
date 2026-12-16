package com.abhi.dsaledger.agent;

import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import tools.jackson.databind.JsonNode;

/** Checks tool arguments written by the model. Anything unexpected is refused, not guessed at. */
public final class ToolArgs {

    /** Bad arguments: the message goes back to the model so it can call again correctly. */
    public static class Invalid extends RuntimeException {
        public Invalid(String message) {
            super(message);
        }
    }

    private ToolArgs() {
    }

    /** The arguments object, refusing properties the schema does not declare. */
    public static JsonNode object(JsonNode input, Set<String> allowed) {
        if (input == null || input.isNull() || input.isMissingNode()) {
            throw new Invalid("arguments must be a JSON object");
        }
        if (!input.isObject()) {
            throw new Invalid("arguments must be a JSON object");
        }
        for (String f : input.propertyNames()) {
            if (!allowed.contains(f)) {
                throw new Invalid("unknown argument: " + f);
            }
        }
        return input;
    }

    public static String requiredString(JsonNode in, String field, int maxLength) {
        String v = optionalString(in, field, maxLength);
        if (v == null || v.isBlank()) {
            throw new Invalid(field + " is required");
        }
        return v;
    }

    public static @Nullable String optionalString(JsonNode in, String field, int maxLength) {
        JsonNode v = in.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isString()) {
            throw new Invalid(field + " must be a string");
        }
        String s = v.asString().trim();
        if (s.length() > maxLength) {
            throw new Invalid(field + " must be at most " + maxLength + " characters");
        }
        return s.isEmpty() ? null : s;
    }

    public static @Nullable Integer optionalInt(JsonNode in, String field, int min, int max) {
        JsonNode v = in.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.canConvertToInt() || !v.isIntegralNumber()) {
            throw new Invalid(field + " must be an integer");
        }
        int i = v.asInt();
        if (i < min || i > max) {
            throw new Invalid(field + " must be between " + min + " and " + max);
        }
        return i;
    }

    public static boolean optionalBoolean(JsonNode in, String field) {
        JsonNode v = in.get(field);
        if (v == null || v.isNull()) {
            return false;
        }
        if (!v.isBoolean()) {
            throw new Invalid(field + " must be true or false");
        }
        return v.asBoolean();
    }

    public static @Nullable String optionalEnum(JsonNode in, String field, List<String> values) {
        String v = optionalString(in, field, 40);
        if (v != null && !values.contains(v)) {
            throw new Invalid(field + " must be one of " + values);
        }
        return v;
    }

    /** A JSON Schema object with these properties ({@code required} may be empty). */
    public static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (!required.isEmpty()) {
            s.put("required", required);
        }
        s.put("additionalProperties", false);
        return s;
    }
}
