package com.example.common.ratelimit;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.common.exception.RateLimitExceededException;
import com.example.common.web.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Method;
import java.util.List;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class RateLimitAspectTest {

    private final RateLimitService rateLimitService = mock(RateLimitService.class);
    private final ClientIpResolver clientIpResolver = mock(ClientIpResolver.class);
    private final AuthRateLimitSecurityEventReporter reporter = mock(AuthRateLimitSecurityEventReporter.class);

    @BeforeEach
    void setUpRequest() {
        HttpServletRequest request = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        SecurityContextHolder.clearContext();
        when(clientIpResolver.resolveOrUnknown(request)).thenReturn("127.0.0.1");
        when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(false);
    }

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectedAuthLimitReportsSecurityEvent() throws Exception {
        RateLimitAspect aspect = new RateLimitAspect(rateLimitService, clientIpResolver, reporter);

        assertThatThrownBy(() -> aspect.checkRateLimit(joinPointFor("authLimited")))
                .isInstanceOf(RateLimitExceededException.class);

        verify(reporter).recordRejected();
    }

    @Test
    void rejectedRequestDoesNotLogPrincipalOrRateLimitKey() throws Exception {
        String email = "private@example.test";
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                email, "ignored", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        RateLimitAspect aspect = new RateLimitAspect(rateLimitService, clientIpResolver, reporter);
        Logger logger = (Logger) LoggerFactory.getLogger(RateLimitAspect.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThatThrownBy(() -> aspect.checkRateLimit(joinPointFor("authLimited")))
                    .isInstanceOf(RateLimitExceededException.class);

            assertThat(appender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .singleElement()
                    .asString()
                    .contains("endpoint=Fixture.authLimited()", "limit=1", "windowSeconds=60")
                    .doesNotContain(email, "rate:limit:");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void rejectedNonAuthLimitDoesNotReportAuthSecurityEvent() throws Exception {
        RateLimitAspect aspect = new RateLimitAspect(rateLimitService, clientIpResolver, reporter);

        assertThatThrownBy(() -> aspect.checkRateLimit(joinPointFor("generalLimited")))
                .isInstanceOf(RateLimitExceededException.class);

        verify(reporter, never()).recordRejected();
    }

    @Test
    void reporterFailureDoesNotReplaceRateLimitException() throws Exception {
        AuthRateLimitSecurityEventReporter failingReporter = () -> {
            throw new IllegalStateException("metrics unavailable");
        };
        RateLimitAspect aspect = new RateLimitAspect(rateLimitService, clientIpResolver, failingReporter);

        assertThatThrownBy(() -> aspect.checkRateLimit(joinPointFor("authLimited")))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void missingReporterDoesNotDisableRateLimitEnforcement() throws Exception {
        RateLimitAspect aspect = new RateLimitAspect(rateLimitService, clientIpResolver, null);

        assertThatThrownBy(() -> aspect.checkRateLimit(joinPointFor("authLimited")))
                .isInstanceOf(RateLimitExceededException.class);
    }

    @Test
    void ipOnlyLimitUsesResolvedClientIpEvenWhenRequestIsAuthenticated() throws Exception {
        String email = "private@example.test";
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                email, "ignored", List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        RateLimitAspect aspect = new RateLimitAspect(rateLimitService, clientIpResolver, reporter);

        assertThatThrownBy(() -> aspect.checkRateLimit(joinPointFor("ipLimited")))
                .isInstanceOf(RateLimitExceededException.class);

        verify(rateLimitService).isAllowed(
                "rate:limit:public:matches-range:Fixture.ipLimited():127.0.0.1",
                60,
                60,
                true);
    }

    private JoinPoint joinPointFor(String methodName) throws Exception {
        Method method = Fixture.class.getDeclaredMethod(methodName);
        MethodSignature signature = mock(MethodSignature.class);
        JoinPoint joinPoint = mock(JoinPoint.class);
        when(signature.getMethod()).thenReturn(method);
        when(signature.toShortString()).thenReturn("Fixture." + methodName + "()");
        when(joinPoint.getSignature()).thenReturn(signature);
        when(joinPoint.getTarget()).thenReturn(new Fixture());
        return joinPoint;
    }

    private static final class Fixture {

        @RateLimit(limit = 1, window = 60, key = "auth:test")
        void authLimited() {
        }

        @RateLimit(limit = 1, window = 60, key = "general:test")
        void generalLimited() {
        }

        @RateLimit(limit = 60, window = 60, key = "public:matches-range", failClosed = true, ipOnly = true)
        void ipLimited() {
        }
    }
}
