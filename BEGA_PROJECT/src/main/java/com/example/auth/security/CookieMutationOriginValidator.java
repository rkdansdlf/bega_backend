package com.example.auth.security;

import com.example.common.config.AllowedOriginResolver;
import com.example.common.exception.ForbiddenBusinessException;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.PatternMatchUtils;
import org.springframework.util.StringUtils;

@Component
@RequiredArgsConstructor
public class CookieMutationOriginValidator {

    private final AllowedOriginResolver allowedOriginResolver;

    public void validate(HttpServletRequest request, String errorCode) {
        String requestOrigin = resolveRequestOrigin(
                request != null ? request.getHeader("Origin") : null,
                request != null ? request.getHeader("Referer") : null);
        List<String> allowedOrigins = allowedOriginResolver.resolve();
        if (isAllowedOrigin(requestOrigin, allowedOrigins)) {
            return;
        }
        throw new ForbiddenBusinessException(errorCode, "허용되지 않은 출처의 쿠키 인증 요청입니다.");
    }

    /**
     * 판정할 출처를 고른다. Origin 이 있으면 Origin 만 쓰고({@code null} 문자열이나 깨진 값도 포함),
     * Referer 는 Origin 이 없거나 비어 있을 때만 대신 쓴다.
     */
    public static String resolveRequestOrigin(String originHeader, String refererHeader) {
        return extractOrigin(StringUtils.hasText(originHeader) ? originHeader : refererHeader);
    }

    public static boolean isAllowedOrigin(String origin, List<String> allowedOrigins) {
        if (!StringUtils.hasText(origin) || allowedOrigins == null) {
            return false;
        }
        for (String allowed : allowedOrigins) {
            if (matchesOriginPattern(origin, allowed)) {
                return true;
            }
        }
        return false;
    }

    public static boolean matchesOriginPattern(String origin, String pattern) {
        if (!StringUtils.hasText(origin) || !StringUtils.hasText(pattern)) {
            return false;
        }
        if (origin.equals(pattern) || PatternMatchUtils.simpleMatch(pattern, origin)) {
            return true;
        }
        try {
            URI originUri = URI.create(origin);
            URI allowedUri = URI.create(pattern.replace(":*", ""));
            return Objects.equals(originUri.getScheme(), allowedUri.getScheme())
                    && Objects.equals(originUri.getHost(), allowedUri.getHost())
                    && (pattern.endsWith(":*") || originUri.getPort() == allowedUri.getPort());
        } catch (IllegalArgumentException ignored) {
            // Invalid origins are rejected.
            return false;
        }
    }

    public static String extractOrigin(String headerValue) {
        if (!StringUtils.hasText(headerValue)) {
            return null;
        }
        try {
            URI uri = URI.create(headerValue);
            if (!StringUtils.hasText(uri.getScheme()) || !StringUtils.hasText(uri.getHost())) {
                return null;
            }
            return uri.getPort() < 0
                    ? "%s://%s".formatted(uri.getScheme(), uri.getHost())
                    : "%s://%s:%d".formatted(uri.getScheme(), uri.getHost(), uri.getPort());
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
