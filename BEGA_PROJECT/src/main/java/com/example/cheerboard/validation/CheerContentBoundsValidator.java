package com.example.cheerboard.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.nio.charset.StandardCharsets;

public final class CheerContentBoundsValidator implements ConstraintValidator<CheerContentBounds, CharSequence> {

    @Override
    public boolean isValid(CharSequence value, ConstraintValidatorContext context) {
        if (value == null) {
            return true;
        }

        int codePoints = Character.codePointCount(value, 0, value.length());
        if (codePoints > CheerContentLimits.MAX_CODE_POINTS) {
            return false;
        }

        return value.toString().getBytes(StandardCharsets.UTF_8).length <= CheerContentLimits.MAX_UTF8_BYTES;
    }
}
