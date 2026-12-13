package com.example.auth.ratelimit;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.auth.service.AuthSecurityMonitoringService;
import com.example.common.ratelimit.RateLimitService;
import com.example.common.web.ClientIpResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@ExtendWith(MockitoExtension.class)
class RateLimitFilterTest {

    @Mock
    private RateLimitService rateLimitService;

    @Mock
    private ClientIpResolver clientIpResolver;

    @Mock
    private AuthSecurityMonitoringService authSecurityMonitoringService;

    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        lenient().when(clientIpResolver.resolveOrUnknown(any())).thenAnswer(invocation ->
                ((MockHttpServletRequest) invocation.getArgument(0)).getRemoteAddr());
        lenient().when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean()))
                .thenReturn(true);
        filter = new RateLimitFilter(
                rateLimitService,
                clientIpResolver,
                authSecurityMonitoringService,
                new ObjectMapper());
    }

    @Test
    void login_usesRedisRateLimitKeyFromResolvedClientIp() throws Exception {
        MockHttpServletResponse response = doLoginRequest("203.0.113.10");

        assertThat(response.getStatus()).isEqualTo(200);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(rateLimitService).isAllowed(keyCaptor.capture(), eq(3), eq(60), eq(true));
        assertThat(keyCaptor.getValue())
                .isEqualTo("rate:limit:auth:login:POST:/api/auth/login:203.0.113.10");
    }

    @Test
    void passwordResetRequest_usesOneHourFailClosedRule() throws Exception {
        doRequest("POST", "/api/auth/password/reset/request", "203.0.113.20");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(rateLimitService).isAllowed(keyCaptor.capture(), eq(3), eq(3600), eq(true));
        assertThat(keyCaptor.getValue())
                .isEqualTo("rate:limit:auth:password-reset-request:POST:/api/auth/password/reset/request:203.0.113.20");
    }

    @Test
    void reissue_usesOneMinuteFailClosedRule() throws Exception {
        doRequest("POST", "/api/auth/reissue", "203.0.113.21");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(rateLimitService).isAllowed(keyCaptor.capture(), eq(20), eq(60), eq(true));
        assertThat(keyCaptor.getValue())
                .isEqualTo("rate:limit:auth:reissue:POST:/api/auth/reissue:203.0.113.21");
    }

    @Test
    void clientError_usesTelemetryRateLimitKeyFromResolvedClientIp() throws Exception {
        doRequest("POST", "/api/client-errors", "203.0.113.60");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(rateLimitService).isAllowed(keyCaptor.capture(), eq(120), eq(60), eq(true));
        assertThat(keyCaptor.getValue())
                .isEqualTo("rate:limit:telemetry:client-error:POST:/api/client-errors:203.0.113.60");
    }

    @Test
    void clientErrorFeedback_usesTelemetryRateLimitKeyFromResolvedClientIp() throws Exception {
        doRequest("POST", "/api/client-errors/feedback", "203.0.113.61");

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(rateLimitService).isAllowed(keyCaptor.capture(), eq(30), eq(60), eq(true));
        assertThat(keyCaptor.getValue())
                .isEqualTo("rate:limit:telemetry:client-feedback:POST:/api/client-errors/feedback:203.0.113.61");
    }

    @Test
    void rejectedClientErrorRequest_returns429JsonWithoutAuthMonitoringEvent() throws Exception {
        when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(false);

        MockHttpServletResponse response = doRequest("POST", "/api/client-errors", "203.0.113.62");

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains("RATE_LIMITED");
        assertThat(response.getContentAsString()).contains("retryAfterSeconds");
        verify(authSecurityMonitoringService, never()).recordAuthRateLimitReject();
    }

    @Test
    void rejectedRequest_returns429JsonAndRecordsMonitoringEvent() throws Exception {
        when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(false);

        MockHttpServletResponse response = doLoginRequest("203.0.113.30");

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains("RATE_LIMITED");
        assertThat(response.getContentAsString()).contains("retryAfterSeconds");
        verify(authSecurityMonitoringService).recordAuthRateLimitReject();
    }

    @Test
    void rejectedRequestDoesNotLogClientIpOrRateLimitKey() throws Exception {
        when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(false);

        Logger logger = (Logger) LoggerFactory.getLogger(RateLimitFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockHttpServletResponse response = doLoginRequest("203.0.113.31");

            assertThat(response.getStatus()).isEqualTo(429);
            assertThat(appender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .singleElement()
                    .asString()
                    .contains("path=/api/auth/login", "retryAfter=60s")
                    .doesNotContain("203.0.113.31", "rate:limit:");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void xForwardedForHeader_isNotTrustedDirectly() throws Exception {
        MockHttpServletRequest request = buildRequest("POST", "/api/auth/login", "203.0.113.40");
        request.addHeader("X-Forwarded-For", "198.51.100.77");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, newPassingChain());

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(rateLimitService).isAllowed(keyCaptor.capture(), eq(3), eq(60), eq(true));
        assertThat(keyCaptor.getValue()).contains("203.0.113.40");
        assertThat(keyCaptor.getValue()).doesNotContain("198.51.100.77");
    }

    @Test
    void nonRateLimitedEndpoint_isPassedThroughWithoutRedisCall() throws Exception {
        MockHttpServletResponse response = doRequest("GET", "/api/some/other/endpoint", "203.0.113.50");

        assertThat(response.getStatus()).isEqualTo(200);
        verifyNoInteractions(rateLimitService, authSecurityMonitoringService);
    }

    @Test
    void oauthEmailConfirmation_onlyRateLimitsPostBodyContract() throws Exception {
        doRequest("GET", "/api/auth/oauth2/email-challenge/confirm", "203.0.113.70");

        verifyNoInteractions(rateLimitService, authSecurityMonitoringService);
    }

    @Test
    void oauthEmailConfirmationPost_usesFifteenMinuteRule() throws Exception {
        doRequest("POST", "/api/auth/oauth2/email-challenge/confirm", "203.0.113.71");

        verify(rateLimitService).isAllowed(anyString(), eq(10), eq(900), eq(true));
    }

    @Test
    void accountRecoveryPosts_useTenPerFifteenMinuteRules() throws Exception {
        doRequest("POST", "/api/auth/account/deletion/recovery", "203.0.113.72");
        doRequest("POST", "/api/auth/account/deletion/recovery/info", "203.0.113.72");

        verify(rateLimitService).isAllowed(
                eq("rate:limit:auth:account-recovery:POST:/api/auth/account/deletion/recovery:203.0.113.72"),
                eq(10), eq(900), eq(true));
        verify(rateLimitService).isAllowed(
                eq("rate:limit:auth:account-recovery-info:POST:/api/auth/account/deletion/recovery/info:203.0.113.72"),
                eq(10), eq(900), eq(true));
    }

    @Test
    void publicSeatViewsGetAndHeadShareFailClosedIpBudget() throws Exception {
        doRequest("GET", "/api/diary/seat-views", "203.0.113.82");
        doRequest("HEAD", "/api/diary/seat-views", "203.0.113.82");
        verify(rateLimitService, org.mockito.Mockito.times(2)).isAllowed(
                eq("rate:limit:public:seat-views:GET:/api/diary/seat-views:203.0.113.82"),
                eq(60), eq(60), eq(true));
    }

    @Test
    void publicMatchRangeGetAndHeadShareFailClosedIpBudget() throws Exception {
        doRequest("GET", "/api/matches/range", "203.0.113.88");
        doRequest("HEAD", "/api/matches/range", "203.0.113.88");

        verify(rateLimitService, org.mockito.Mockito.times(2)).isAllowed(
                eq("rate:limit:public:match-range:GET:/api/matches/range:203.0.113.88"),
                eq(60), eq(60), eq(true));
    }

    @Test
    void publicMatchRangeMatrixParameterCannotBypassIpBudget() throws Exception {
        doRequest("GET", "/api/matches/range;v=1", "203.0.113.92");

        verify(rateLimitService).isAllowed(
                eq("rate:limit:public:match-range:GET:/api/matches/range:203.0.113.92"),
                eq(60), eq(60), eq(true));
    }

    @Test
    void publicMatchRangeEncodedPathSegmentCannotBypassIpBudget() throws Exception {
        doRequest("GET", "/api/matches/%72ange", "203.0.113.93");

        verify(rateLimitService).isAllowed(
                eq("rate:limit:public:match-range:GET:/api/matches/range:203.0.113.93"),
                eq(60), eq(60), eq(true));
    }

    @Test
    void publicMatchRangeEncodedSlashInMatrixParameterCannotBypassIpBudget() throws Exception {
        doRequest("GET", "/api/matches/range;v=1%2F2", "203.0.113.94");

        verify(rateLimitService).isAllowed(
                eq("rate:limit:public:match-range:GET:/api/matches/range:203.0.113.94"),
                eq(60), eq(60), eq(true));
    }

    @Test
    void publicMatchRangeReadReturns429WhenBudgetIsExhausted() throws Exception {
        when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(false);

        MockHttpServletResponse response = doRequest("GET", "/api/matches/range", "203.0.113.89");

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains("RATE_LIMITED");
    }

    @Test
    void publicMatchRangeReadFailsClosedWhenRedisIsUnavailable() throws Exception {
        var redis = org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        when(redis.execute(any(), org.mockito.ArgumentMatchers.anyList(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("unavailable"));
        var realFilter = new RateLimitFilter(new RateLimitService(redis), clientIpResolver,
                authSecurityMonitoringService, new ObjectMapper());
        var request = new MockHttpServletRequest("GET", "/api/matches/range");
        request.setRemoteAddr("203.0.113.90");
        var response = new MockHttpServletResponse();
        FilterChain chain = org.mockito.Mockito.mock(FilterChain.class);

        realFilter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        verifyNoInteractions(chain);
    }

    @Test
    void publicMatchRangeRuleDoesNotMatchNeighboringPaths() throws Exception {
        doRequest("GET", "/api/matches/range-extra", "203.0.113.91");
        doRequest("GET", "/api/matches/range/other", "203.0.113.91");

        verifyNoInteractions(rateLimitService, authSecurityMonitoringService);
    }

    @Test
    void rejectedPublicSeatViewReadReturns429() throws Exception {
        when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(false);
        MockHttpServletResponse response = doRequest("GET", "/api/diary/seat-views", "203.0.113.83");
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains("RATE_LIMITED");
    }

    @Test
    void publicSeatViewReadDoesNotReachControllerWhenRedisFails() throws Exception {
        var redis = org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        when(redis.execute(any(), org.mockito.ArgumentMatchers.anyList(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("unavailable"));
        var realFilter = new RateLimitFilter(new RateLimitService(redis), clientIpResolver,
                authSecurityMonitoringService, new ObjectMapper());
        var request = new MockHttpServletRequest("GET", "/api/diary/seat-views");
        request.setRemoteAddr("203.0.113.83");
        var response = new MockHttpServletResponse();
        FilterChain chain = org.mockito.Mockito.mock(FilterChain.class);

        realFilter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        verifyNoInteractions(chain);
    }

    @Test
    void publicSeatViewRuleDoesNotMatchOtherPaths() throws Exception {
        doRequest("GET", "/api/diary/seat-views-other", "203.0.113.84");
        verify(rateLimitService, never()).isAllowed(anyString(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    void publicPartyListRoutesShareOneFailClosedIpBudget() throws Exception {
        doRequest("GET", "/api/parties", "203.0.113.85");
        doRequest("GET", "/api/parties/status/PENDING", "203.0.113.85");
        doRequest("GET", "/api/parties/profile/example", "203.0.113.85");
        doRequest("GET", "/api/parties/search", "203.0.113.85");
        doRequest("HEAD", "/api/parties/upcoming", "203.0.113.85");

        verify(rateLimitService, org.mockito.Mockito.times(5)).isAllowed(
                eq("rate:limit:public:party-list:GET:/api/parties/public-list:203.0.113.85"),
                eq(60), eq(60), eq(true));
    }

    @Test
    void publicPartyRootRuleDoesNotMatchOtherPartyPaths() throws Exception {
        doRequest("GET", "/api/parties-extra", "203.0.113.85");
        doRequest("GET", "/api/parties/1", "203.0.113.85");

        verifyNoInteractions(rateLimitService, authSecurityMonitoringService);
    }

    @Test
    void rejectedPublicPartyListReadReturns429() throws Exception {
        when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(false);

        MockHttpServletResponse response = doRequest("GET", "/api/parties/search", "203.0.113.86");

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains("RATE_LIMITED");
        verify(authSecurityMonitoringService, never()).recordAuthRateLimitReject();
    }

    @Test
    void publicPartyListReadsFailClosedWhenRedisIsUnavailable() throws Exception {
        var redis = org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        when(redis.execute(any(), org.mockito.ArgumentMatchers.anyList(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("unavailable"));
        var realFilter = new RateLimitFilter(new RateLimitService(redis), clientIpResolver,
                authSecurityMonitoringService, new ObjectMapper());
        var request = new MockHttpServletRequest("GET", "/api/parties");
        request.setRemoteAddr("203.0.113.87");
        var response = new MockHttpServletResponse();
        FilterChain chain = org.mockito.Mockito.mock(FilterChain.class);

        realFilter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        verifyNoInteractions(chain);
    }

    @Test
    void publicHostReviewPagesShareOneFailClosedIpBudget() throws Exception {
        doRequest("GET", "/api/reviews/host/first-host", "203.0.113.95");
        doRequest("HEAD", "/api/reviews/host/second-host", "203.0.113.95");
        doRequest("GET", "/api/reviews/host/third-host", "203.0.113.97");

        verify(rateLimitService, org.mockito.Mockito.times(2)).isAllowed(
                eq("rate:limit:public:host-reviews:GET:/api/reviews/host/:203.0.113.95"),
                eq(60), eq(60), eq(true));
        verify(rateLimitService).isAllowed(
                eq("rate:limit:public:host-reviews:GET:/api/reviews/host/:203.0.113.97"),
                eq(60), eq(60), eq(true));
    }

    @Test
    void publicHostReviewRateLimitDoesNotMatchNeighboringPaths() throws Exception {
        doRequest("GET", "/api/reviews/hostile/handle", "203.0.113.98");

        verifyNoInteractions(rateLimitService, authSecurityMonitoringService);
    }

    @Test
    void publicHostReviewReadsFailClosedWhenRedisIsUnavailable() throws Exception {
        var redis = org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        when(redis.execute(any(), org.mockito.ArgumentMatchers.anyList(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("unavailable"));
        var realFilter = new RateLimitFilter(new RateLimitService(redis), clientIpResolver,
                authSecurityMonitoringService, new ObjectMapper());
        var request = new MockHttpServletRequest("GET", "/api/reviews/host/host-handle");
        request.setRemoteAddr("203.0.113.96");
        var response = new MockHttpServletResponse();
        FilterChain chain = org.mockito.Mockito.mock(FilterChain.class);

        realFilter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains("RATE_LIMITED");
        verifyNoInteractions(chain);
    }

    @Test
    void publicHomeReadsShareOneFailClosedIpBudget() throws Exception {
        doRequest("GET", "/api/home/bootstrap", "203.0.113.80");
        doRequest("HEAD", "/api/home/widgets", "203.0.113.80");
        doRequest("GET", "/api/home/widgets", "203.0.113.80");
        doRequest("GET", "/api/home/navigation", "203.0.113.80");

        verify(rateLimitService, org.mockito.Mockito.times(4)).isAllowed(
                eq("rate:limit:public:home-read:GET:/api/home/:203.0.113.80"),
                eq(60), eq(60), eq(true));
    }

    @Test
    void rejectedHomeReadStopsBeforeTheEndpoint() throws Exception {
        when(rateLimitService.isAllowed(anyString(), anyInt(), anyInt(), anyBoolean())).thenReturn(false);

        MockHttpServletResponse response = doRequest("HEAD", "/api/home/bootstrap", "203.0.113.81");

        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        assertThat(response.getContentAsString()).contains("RATE_LIMITED");
        verify(rateLimitService).isAllowed(
                eq("rate:limit:public:home-read:GET:/api/home/:203.0.113.81"),
                eq(60), eq(60), eq(true));
        verify(authSecurityMonitoringService, never()).recordAuthRateLimitReject();
    }

    private MockHttpServletResponse doLoginRequest(String ip) throws Exception {
        return doRequest("POST", "/api/auth/login", ip);
    }

    private MockHttpServletResponse doRequest(String method, String path, String ip) throws Exception {
        MockHttpServletRequest request = buildRequest(method, path, ip);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, newPassingChain());
        return response;
    }

    private FilterChain newPassingChain() {
        return (request, response) -> ((MockHttpServletResponse) response).setStatus(200);
    }

    private MockHttpServletRequest buildRequest(String method, String path, String ip) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod(method);
        request.setRequestURI(path);
        request.setRemoteAddr(ip);
        return request;
    }
}
