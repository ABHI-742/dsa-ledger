package com.abhi.dsaledger.web;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;

/**
 * Bean Validation for {@link WebUrls#isSafe}: a link that is safe to put in an {@code href}, meaning an absolute
 * {@code http} or {@code https} URL with a host. Null or empty is allowed (the field is optional). Anything else is refused, above all {@code javascript:},
 * {@code data:} and {@code vbscript:} URLs, which would run script when a user clicks the link (stored XSS).
 *
 * <p>Also refused: user info ({@code https://trusted.example@evil.example} reads as one site and opens another),
 * whitespace and control characters (browsers strip them, which can turn a harmless-looking value into a
 * script URL), and relative or scheme-relative URLs.
 */
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = WebUrl.Validator.class)
public @interface WebUrl {

    String message() default "must be an http or https URL";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    class Validator implements ConstraintValidator<WebUrl, String> {
        @Override
        public boolean isValid(String value, ConstraintValidatorContext context) {
            return value == null || value.isEmpty() || WebUrls.isSafe(value);
        }
    }
}
