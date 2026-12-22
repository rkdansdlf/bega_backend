package com.example.auth.filter;

import com.example.auth.security.CookieMutationOriginValidator;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

public class JWTFilterCORSOriginTest {

    @Test
    public void testMatchesOriginPatternWithWildcard() {
        // Define origin strings
        String pattern = "https://*.frontend-dfl.pages.dev";
        String validOrigin = "https://pr-123.frontend-dfl.pages.dev";
        String validOrigin2 = "https://test.frontend-dfl.pages.dev";
        String invalidOrigin = "https://pr-123.anothertest.pages.dev";

        assertThat(CookieMutationOriginValidator.matchesOriginPattern(validOrigin, pattern)).isTrue();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(validOrigin2, pattern)).isTrue();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(invalidOrigin, pattern)).isFalse();
    }
}
