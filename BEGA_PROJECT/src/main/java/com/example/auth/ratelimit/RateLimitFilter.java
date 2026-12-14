package com.example.auth.ratelimit;

import com.example.common.web.ClientIpBucket;
import com.example.auth.service.AuthSecurityMonitoringService;
import com.example.common.dto.ApiResponse;
import com.example.common.ratelimit.RateLimitService;
import com.example.common.web.ClientIpResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * [Security Fix - High #1] 인증 엔드포인트와 공개 텔레메트리에 대한 IP 기반 Rate Limiting.
 * A04 — Insecure Design / CWE-307 (Improper Restriction of Excessive Authentication Attempts)
 *
 * <p>기존 Redis 기반 RateLimitService를 사용해 다중 인스턴스에서도 동일하게 동작한다.</p>
 *
 * <p>보호 대상:
 * <ul>
 *   <li>POST /api/auth/login — 3 req/min per IP</li>
 *   <li>POST /api/auth/reissue — 20 req/min per IP</li>
 *   <li>POST /api/auth/signup — 3 req/hour per IP</li>
 *   <li>POST /api/auth/password-reset/request — 3 req/hour per IP</li>
 *   <li>POST /api/auth/password/reset/request — 3 req/hour per IP (legacy alias)</li>
 *   <li>POST /api/client-errors — 120 req/min per IP</li>
 *   <li>POST /api/client-errors/feedback — 30 req/min per IP</li>
 *   <li>Public match range GET endpoint — 60 req/min per IP</li>
 *   <li>Public party list GET endpoints — 60 req/min per IP across the list routes</li>
 *   <li>Public host-review pages — 60 req/min per IP across host handles</li>
 * </ul>
 */
@Slf4j
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final String PUBLIC_PARTY_LIST_BUCKET_PATH = "/api/parties/public-list";

    private static final List<RateLimitRule> RULES = List.of(
            new RateLimitRule("POST", "/api/auth/login", "auth:login", 3, 60),
            new RateLimitRule("POST", "/api/auth/reissue", "auth:reissue", 20, 60),
            new RateLimitRule("POST", "/api/auth/signup", "auth:signup", 3, 3600),
            new RateLimitRule("POST", "/api/auth/password-reset/request", "auth:password-reset-request", 3, 3600),
            new RateLimitRule("POST", "/api/auth/password/reset/request", "auth:password-reset-request", 3, 3600),
            new RateLimitRule("POST", "/api/auth/oauth2/email-challenge/confirm", "auth:oauth-email-challenge-confirm", 10, 900),
            new RateLimitRule("POST", "/api/auth/account/deletion/recovery", "auth:account-recovery", 10, 900),
            new RateLimitRule("POST", "/api/auth/account/deletion/recovery/info", "auth:account-recovery-info", 10, 900),
            new RateLimitRule("POST", "/api/client-errors", "telemetry:client-error", 120, 60),
            new RateLimitRule("POST", "/api/client-errors/feedback", "telemetry:client-feedback", 30, 60),
            new RateLimitRule("POST", "/api/dm/messages", "dm:send", 60, 60),
            new RateLimitRule("DELETE", "/api/dm/messages/", "dm:delete", 30, 60, true),
            new RateLimitRule("GET", "/api/home/", "public:home-read", 60, 60, true),
            new RateLimitRule("GET", "/api/diary/seat-views", "public:seat-views", 60, 60),
            new RateLimitRule("GET", "/api/matches/range", "public:match-range", 60, 60),
            new RateLimitRule("GET", "/api/parties", "public:party-list", 60, 60,
                    false, PUBLIC_PARTY_LIST_BUCKET_PATH),
            new RateLimitRule("GET", "/api/parties/status/", "public:party-list", 60, 60, true,
                    PUBLIC_PARTY_LIST_BUCKET_PATH),
            new RateLimitRule("GET", "/api/parties/profile/", "public:party-list", 60, 60, true,
                    PUBLIC_PARTY_LIST_BUCKET_PATH),
            new RateLimitRule("GET", "/api/parties/search", "public:party-list", 60, 60,
                    false, PUBLIC_PARTY_LIST_BUCKET_PATH),
            new RateLimitRule("GET", "/api/parties/upcoming", "public:party-list", 60, 60,
                    false, PUBLIC_PARTY_LIST_BUCKET_PATH),
            new RateLimitRule("GET", "/api/reviews/host/", "public:host-reviews", 60, 60, true)
    );

    private final RateLimitService rateLimitService;
    private final ClientIpResolver clientIpResolver;
    private final AuthSecurityMonitoringService authSecurityMonitoringService;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(
            RateLimitService rateLimitService,
            ClientIpResolver clientIpResolver,
            AuthSecurityMonitoringService authSecurityMonitoringService,
            ObjectMapper objectMapper) {
        this.rateLimitService = Objects.requireNonNull(rateLimitService);
        this.clientIpResolver = Objects.requireNonNull(clientIpResolver);
        this.authSecurityMonitoringService = Objects.requireNonNull(authSecurityMonitoringService);
        this.objectMapper = Objects.requireNonNull(objectMapper);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        RateLimitRule rule = matchRule(request);
        if (rule == null) {
            chain.doFilter(request, response);
            return;
        }

        String clientIp = resolveClientIp(request);
        String key = rule.redisKey(clientIp);
        if (rateLimitService.isAllowed(key, rule.limit, rule.windowSeconds, true)) {
            chain.doFilter(request, response);
            return;
        }

        long retryAfterSeconds = Math.max(1L, rule.windowSeconds);
        if (rule.recordsAuthMonitoring()) {
            authSecurityMonitoringService.recordAuthRateLimitReject();
        }
        log.warn("Rate limit exceeded path={} retryAfter={}s", rule.path, retryAfterSeconds);
        writeTooManyRequests(response, retryAfterSeconds);
    }

    private RateLimitRule matchRule(HttpServletRequest request) {
        String method = "HEAD".equalsIgnoreCase(request.getMethod())
                ? HttpMethod.GET.name()
                : request.getMethod();
        String path = normalizePathForRateLimit(request.getRequestURI());
        for (RateLimitRule rule : RULES) {
            if (rule.matches(method, path)) {
                return rule;
            }
        }
        return null;
    }

    private String normalizePathForRateLimit(String requestPath) {
        String[] segments = requestPath.split("/", -1);
        for (int index = 0; index < segments.length; index++) {
            // Remove matrix values before decoding so an encoded slash in a value stays out of the path.
            int parameterStart = segments[index].indexOf(';');
            if (parameterStart >= 0) {
                segments[index] = segments[index].substring(0, parameterStart);
            }

            try {
                segments[index] = UriUtils.decode(segments[index], StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ignored) {
                // The servlet container remains responsible for malformed URI escapes.
            }

            int decodedParameterStart = segments[index].indexOf(';');
            if (decodedParameterStart >= 0) {
                segments[index] = segments[index].substring(0, decodedParameterStart);
            }
        }
        return String.join("/", segments);
    }

    private String resolveClientIp(HttpServletRequest request) {
        return ClientIpBucket.of(clientIpResolver.resolveOrUnknown(request));
    }

    private void writeTooManyRequests(HttpServletResponse response, long retryAfterSeconds) throws IOException {
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(),
                ApiResponse.error(
                        "RATE_LIMITED",
                        "너무 많은 요청을 보냈습니다. 잠시 후 다시 시도해주세요.",
                        Map.of("retryAfterSeconds", retryAfterSeconds)));
    }

    private record RateLimitRule(
            String method,
            String path,
            String ruleKey,
            int limit,
            int windowSeconds,
            boolean prefixMatch,
            String bucketPath) {
        RateLimitRule(String method, String path, String ruleKey, int limit, int windowSeconds) {
            this(method, path, ruleKey, limit, windowSeconds, false, path);
        }

        RateLimitRule(String method, String path, String ruleKey, int limit, int windowSeconds, boolean prefixMatch) {
            this(method, path, ruleKey, limit, windowSeconds, prefixMatch, path);
        }

        RateLimitRule {
            Objects.requireNonNull(method);
            Objects.requireNonNull(path);
            Objects.requireNonNull(ruleKey);
            Objects.requireNonNull(bucketPath);
            HttpMethod.valueOf(method);
        }

        boolean matches(String requestMethod, String requestPath) {
            if (!method.equalsIgnoreCase(requestMethod)) {
                return false;
            }
            return prefixMatch ? requestPath.startsWith(path) : path.equals(requestPath);
        }

        String redisKey(String clientIp) {
            return String.format("rate:limit:%s:%s:%s:%s", ruleKey, method, bucketPath, clientIp);
        }

        boolean recordsAuthMonitoring() {
            return ruleKey.startsWith("auth:");
        }
    }
}
