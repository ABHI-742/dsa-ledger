package com.abhi.dsaledger.auth;

import java.util.List;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/** Spring creates this through its own factory, so the policy bean is injected. */
public class ValidPasswordValidator implements ConstraintValidator<ValidPassword, ValidPassword.Candidate> {

    private final PasswordPolicy policy;

    public ValidPasswordValidator(PasswordPolicy policy) {
        this.policy = policy;
    }

    @Override
    public boolean isValid(ValidPassword.Candidate value, ConstraintValidatorContext ctx) {
        if (value == null || value.password() == null) {
            return true; // @NotBlank on the field reports a missing password
        }
        List<String> problems = policy.check(value.password(), value.username());
        if (problems.isEmpty()) {
            return true;
        }
        ctx.disableDefaultConstraintViolation();
        for (String p : problems) {
            ctx.buildConstraintViolationWithTemplate(p).addPropertyNode("password").addConstraintViolation();
        }
        return false;
    }
}
