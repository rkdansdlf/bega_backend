package com.example.common.ratelimit;

import com.example.common.exception.RateLimitExceededException;
import com.example.common.web.ClientIpBucket;
import com.example.common.web.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.jspecify.annotations.Nullable;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;

@Slf4j
@Aspect
@Component
public class RateLimitAspect {

    private final RateLimitService rateLimitService;
    private final ClientIpResolver clientIpResolver;
    private final AuthRateLimitSecurityEventReporter authRateLimitSecurityEventReporter;

    public RateLimitAspect(
            RateLimitService rateLimitService,
            ClientIpResolver clientIpResolver,
            @Nullable AuthRateLimitSecurityEventReporter authRateLimitSecurityEventReporter) {
        this.rateLimitService = rateLimitService;
        this.clientIpResolver = clientIpResolver;
        this.authRateLimitSecurityEventReporter = authRateLimitSecurityEventReporter != null
                ? authRateLimitSecurityEventReporter
                : () -> { };
    }

    @Before("@annotation(com.example.common.ratelimit.RateLimit)")
    public void checkRateLimit(JoinPoint joinPoint) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Method method = signature.getMethod();
        RateLimit annotation = org.springframework.core.annotation.AnnotationUtils.findAnnotation(method,
                RateLimit.class);
        if (annotation == null) {
            try {
                annotation = joinPoint.getTarget().getClass()
                        .getMethod(method.getName(), method.getParameterTypes())
                        .getAnnotation(RateLimit.class);
            } catch (NoSuchMethodException e) {
                // Ignore
            }
        }
        if (annotation == null)
            return; // defensive

        String key = generateKey(joinPoint, annotation);
        int limit = annotation.limit();
        int window = annotation.window();

        if (!rateLimitService.isAllowed(key, limit, window, annotation.failClosed())) {
            if (isAuthRateLimit(annotation)) {
                try {
                    authRateLimitSecurityEventReporter.recordRejected();
                } catch (RuntimeException exception) {
                    log.warn("Failed to record auth rate-limit security event", exception);
                }
            }
            log.warn("Rate limit exceeded endpoint={} limit={} windowSeconds={}",
                    signature.toShortString(), limit, window);
            throw new RateLimitExceededException("너무 많은 요청을 보냈습니다. 잠시 후 다시 시도해주세요.");
        }
    }

    private String generateKey(JoinPoint joinPoint, RateLimit annotation) {
        ServletRequestAttributes attributes = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return "rate:limit:unknown";
        }
        HttpServletRequest request = attributes.getRequest();

        // 1. 엔드포인트 정보
        String endpoint = joinPoint.getSignature().toShortString();

        // 2. 식별자 정보 (로그인 시 ID, 비로그인 시 IP)
        String clientIdentifier;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();

        if (annotation.ipOnly()) {
            clientIdentifier = ClientIpBucket.of(clientIpResolver.resolveOrUnknown(request));
        } else if (auth != null && auth.isAuthenticated() && !auth.getPrincipal().equals("anonymousUser")) {
            clientIdentifier = auth.getName(); // Email or Username
        } else {
            clientIdentifier = ClientIpBucket.of(clientIpResolver.resolveOrUnknown(request));
        }

        // 3. 사용자 정의 키가 있으면 추가
        String customKey = annotation.key();
        if (!customKey.isEmpty()) {
            return String.format("rate:limit:%s:%s:%s", customKey, endpoint, clientIdentifier);
        }

        return String.format("rate:limit:%s:%s", endpoint, clientIdentifier);
    }

    private boolean isAuthRateLimit(RateLimit annotation) {
        return annotation != null && annotation.key().startsWith("auth:");
    }
}
