package com.example.cheerboard.dto;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.util.List;
import org.junit.jupiter.api.Test;

class CheerContentBoundsValidationTest {

    @Test
    void createAndUpdateAcceptTheExactCodePointAndUtf8ByteLimits() {
        String maximumAscii = "a".repeat(5_000);
        String maximumFourByteCharacters = "😀".repeat(5_000);
        assertThat(maximumFourByteCharacters.codePointCount(0, maximumFourByteCharacters.length())).isEqualTo(5_000);
        assertThat(maximumFourByteCharacters.getBytes(java.nio.charset.StandardCharsets.UTF_8)).hasSize(20_000);

        withValidator(validator -> {
            assertThat(validator.validate(new CreatePostReq("LG", maximumAscii, List.of(), "NORMAL"))).isEmpty();
            assertThat(validator.validate(new UpdatePostReq(maximumFourByteCharacters))).isEmpty();
        });
    }

    @Test
    void createAndUpdateRejectContentOverEitherSharedBoundary() {
        String overCodePointLimit = "한".repeat(5_001);
        String overWorstCaseUtf8Limit = "😀".repeat(5_001);

        withValidator(validator -> {
            assertThat(validator.validate(new CreatePostReq("LG", overCodePointLimit, List.of(), "NORMAL")))
                    .extracting(violation -> violation.getPropertyPath().toString())
                    .contains("content");
            assertThat(validator.validate(new UpdatePostReq(overWorstCaseUtf8Limit)))
                    .extracting(violation -> violation.getPropertyPath().toString())
                    .contains("content");
        });
    }

    private void withValidator(java.util.function.Consumer<Validator> assertion) {
        try (ValidatorFactory factory = Validation.buildDefaultValidatorFactory()) {
            assertion.accept(factory.getValidator());
        }
    }
}
