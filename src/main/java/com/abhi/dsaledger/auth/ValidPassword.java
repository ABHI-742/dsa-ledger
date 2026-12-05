package com.abhi.dsaledger.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

/**
 * Bean Validation constraint for a request record that has {@code password()} and {@code username()}
 * accessors: applies {@link PasswordPolicy}, reporting each broken rule on the {@code password} field.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = ValidPasswordValidator.class)
public @interface ValidPassword {

    String message() default "password does not meet the policy";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};

    /** Implemented by request bodies that carry a new password. */
    interface Candidate {
        String username();

        String password();
    }
}
