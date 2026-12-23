package com.example.auth.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.common.config.AllowedOriginResolver;
import com.example.common.exception.ForbiddenBusinessException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class CookieMutationOriginValidatorTest {

    private final AllowedOriginResolver allowedOriginResolver = mock(AllowedOriginResolver.class);
    private final CookieMutationOriginValidator validator = new CookieMutationOriginValidator(allowedOriginResolver);

    @Test
    void acceptsAllowedOrigin() {
        when(allowedOriginResolver.resolve()).thenReturn(List.of("https://www.begabaseball.xyz"));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/logout");
        request.addHeader("Origin", "https://www.begabaseball.xyz");

        assertThatCode(() -> validator.validate(request, "INVALID_LOGOUT_ORIGIN"))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsMissingOriginAndReferer() {
        when(allowedOriginResolver.resolve()).thenReturn(List.of("https://www.begabaseball.xyz"));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/logout");

        assertThatThrownBy(() -> validator.validate(request, "INVALID_LOGOUT_ORIGIN"))
                .isInstanceOf(ForbiddenBusinessException.class);
    }

    @Test
    void rejectsCrossOriginReferer() {
        when(allowedOriginResolver.resolve()).thenReturn(List.of("https://www.begabaseball.xyz"));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/logout");
        request.addHeader("Referer", "https://evil.example/logout");

        assertThatThrownBy(() -> validator.validate(request, "INVALID_LOGOUT_ORIGIN"))
                .isInstanceOf(ForbiddenBusinessException.class);
    }

    @Test
    void extractOriginStripsPathAndPreservesExplicitPort() {
        assertThat(CookieMutationOriginValidator.extractOrigin("https://www.begabaseball.xyz/mypage?tab=1"))
                .isEqualTo("https://www.begabaseball.xyz");
        assertThat(CookieMutationOriginValidator.extractOrigin("http://localhost:5176/login"))
                .isEqualTo("http://localhost:5176");
        assertThat(CookieMutationOriginValidator.extractOrigin("null")).isNull();
        assertThat(CookieMutationOriginValidator.extractOrigin("not a uri")).isNull();
        assertThat(CookieMutationOriginValidator.extractOrigin("")).isNull();
        assertThat(CookieMutationOriginValidator.extractOrigin(null)).isNull();
    }

    @Test
    void isAllowedOriginHandlesNullEmptyAndPatterns() {
        assertThat(CookieMutationOriginValidator.isAllowedOrigin(null, List.of("https://www.begabaseball.xyz")))
                .isFalse();
        assertThat(CookieMutationOriginValidator.isAllowedOrigin("https://www.begabaseball.xyz", null))
                .isFalse();
        assertThat(CookieMutationOriginValidator.isAllowedOrigin("https://www.begabaseball.xyz", List.of()))
                .isFalse();
        assertThat(CookieMutationOriginValidator.isAllowedOrigin(
                "https://pr-12.frontend-dfl.pages.dev",
                List.of("https://*.frontend-dfl.pages.dev")))
                .isTrue();
        assertThat(CookieMutationOriginValidator.isAllowedOrigin(
                "http://localhost:5176",
                List.of("http://localhost:*")))
                .isTrue();
        assertThat(CookieMutationOriginValidator.isAllowedOrigin(
                "https://evil.example",
                List.of("https://www.begabaseball.xyz")))
                .isFalse();
    }

    @Test
    void matchesOriginPatternHandlesWildcardPortAndInvalidValues() {
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(
                "https://pr-123.frontend-dfl.pages.dev", "https://*.frontend-dfl.pages.dev"))
                .isTrue();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(
                "https://pr-123.anothertest.pages.dev", "https://*.frontend-dfl.pages.dev"))
                .isFalse();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(
                "http://localhost:8080", "http://localhost:*"))
                .isTrue();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(
                "https://localhost:8080", "http://localhost:*"))
                .isFalse();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(
                "http://localhost:8080", "http://localhost:5176"))
                .isFalse();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(
                "https://www.begabaseball.xyz", ""))
                .isFalse();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(
                null, "https://www.begabaseball.xyz"))
                .isFalse();
    }

    @Test
    void rejectsDisallowedOriginEvenWhenRefererIsAllowed() {
        when(allowedOriginResolver.resolve()).thenReturn(List.of("https://www.begabaseball.xyz"));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/logout");
        request.addHeader("Origin", "https://evil.example");
        request.addHeader("Referer", "https://www.begabaseball.xyz/mypage");

        assertThatThrownBy(() -> validator.validate(request, "INVALID_LOGOUT_ORIGIN"))
                .isInstanceOf(ForbiddenBusinessException.class);
    }

    @Test
    void rejectsOpaqueOrMalformedOriginEvenWhenRefererIsAllowed() {
        when(allowedOriginResolver.resolve()).thenReturn(List.of("https://www.begabaseball.xyz"));
        for (String origin : List.of("null", "not a uri")) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/logout");
            request.addHeader("Origin", origin);
            request.addHeader("Referer", "https://www.begabaseball.xyz/mypage");

            assertThatThrownBy(() -> validator.validate(request, "INVALID_LOGOUT_ORIGIN"))
                    .as(origin)
                    .isInstanceOf(ForbiddenBusinessException.class);
        }
    }

    @Test
    void fallsBackToRefererWhenOriginIsBlank() {
        when(allowedOriginResolver.resolve()).thenReturn(List.of("https://www.begabaseball.xyz"));
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/logout");
        request.addHeader("Origin", "  ");
        request.addHeader("Referer", "https://www.begabaseball.xyz/mypage");

        assertThatCode(() -> validator.validate(request, "INVALID_LOGOUT_ORIGIN"))
                .doesNotThrowAnyException();
    }

    @Test
    void extractOriginDropsUserInfoAndKeepsRealHost() {
        assertThat(CookieMutationOriginValidator.extractOrigin("https://user:pass@www.begabaseball.xyz/mypage"))
                .isEqualTo("https://www.begabaseball.xyz");
        assertThat(CookieMutationOriginValidator.extractOrigin("https://www.begabaseball.xyz@evil.example/"))
                .isEqualTo("https://evil.example");
    }

    @Test
    void explicitDefaultPortDoesNotMatchPatternWithoutPort() {
        String origin = CookieMutationOriginValidator.extractOrigin("https://www.begabaseball.xyz:443/mypage");

        assertThat(origin).isEqualTo("https://www.begabaseball.xyz:443");
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(origin, "https://www.begabaseball.xyz"))
                .isFalse();
        assertThat(CookieMutationOriginValidator.matchesOriginPattern(origin, "https://www.begabaseball.xyz:*"))
                .isTrue();
    }
}
