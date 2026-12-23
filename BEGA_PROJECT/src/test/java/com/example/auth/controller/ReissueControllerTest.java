package com.example.auth.controller;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.auth.entity.RefreshToken;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.RefreshRepository;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.AuthSessionService;
import com.example.auth.service.AuthSessionMetadataResolver;
import com.example.auth.service.AuthSecurityMonitoringService;
import com.example.auth.service.RefreshTokenReuseDetector;
import com.example.auth.service.RefreshTokenDigestService;
import com.example.auth.service.RefreshTokenRevocationService;
import com.example.auth.service.ReissueService;
import com.example.auth.util.AuthCookieUtil;
import com.example.auth.util.JWTUtil;
import com.example.common.config.AllowedOriginResolver;
import com.example.common.dto.ApiResponse;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.ForbiddenBusinessException;
import com.example.common.exception.InvalidAuthorException;
import com.example.common.exception.RefreshTokenRevokeFailedException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReissueControllerTest {

    @Mock
    private JWTUtil jwtUtil;

    @Mock
    private RefreshRepository refreshRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private AuthSessionService authSessionService;

    @Mock
    private AuthSecurityMonitoringService authSecurityMonitoringService;

    @Mock
    private RefreshTokenReuseDetector refreshTokenReuseDetector;

    @Mock
    private RefreshTokenRevocationService refreshTokenRevocationService;

    private ReissueController createController() {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("prod");
        AllowedOriginResolver allowedOriginResolver = new AllowedOriginResolver(
                environment,
                "http://localhost:5176",
                false);
        AuthCookieUtil authCookieUtil = new AuthCookieUtil(false);
        lenient().when(authSessionService.resolveRequestMetadata(any())).thenReturn(
                new AuthSessionMetadataResolver.SessionMetadata(
                        "desktop",
                        "Desktop",
                        "Chrome",
                        "macOS",
                        "127.0.0.1",
                        java.time.LocalDateTime.now()));
        ReissueService reissueService = new ReissueService(
                jwtUtil,
                refreshRepository,
                userRepository,
                authSessionService,
                authSecurityMonitoringService,
                refreshTokenReuseDetector,
                refreshTokenRevocationService,
                identityDigestService());
        UserEntity validUser = mock(UserEntity.class);
        lenient().when(validUser.getId()).thenReturn(42L);
        lenient().when(validUser.getEmail()).thenReturn("test@test.com");
        lenient().when(validUser.isEnabled()).thenReturn(true);
        lenient().when(validUser.isLocked()).thenReturn(false);
        lenient().when(validUser.getTokenVersion()).thenReturn(0);
        lenient().when(jwtUtil.getUserId(anyString())).thenReturn(42L);
        lenient().when(jwtUtil.getTokenVersion(anyString())).thenReturn(0);
        lenient().when(userRepository.findByIdForWrite(42L)).thenReturn(Optional.of(validUser));
        return new ReissueController(
                authCookieUtil,
                authSessionService,
                authSecurityMonitoringService,
                allowedOriginResolver,
                reissueService);
    }

    private RefreshTokenDigestService identityDigestService() {
        return new RefreshTokenDigestService("test-refresh-token-pepper-value") {
            @Override
            public String digest(String rawToken) {
                return rawToken;
            }
        };
    }

    @Test
    @DisplayName("리프레시 토큰이 없으면 예외를 던진다")
    void reissue_missingRefreshToken_throwsBadRequest() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(authSessionService.extractRefreshToken(request)).thenReturn(null);

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOf(BadRequestBusinessException.class);

        verify(authSecurityMonitoringService).recordRefreshReissueReject("REFRESH_TOKEN_MISSING");
    }

    @Test
    @DisplayName("허용되지 않은 Origin이 있으면 재발급을 차단한다")
    void reissue_invalidOrigin_throwsForbidden() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Origin", "http://evil.test");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(authSessionService.resolveRequestMetadata(request)).thenReturn(
                new AuthSessionMetadataResolver.SessionMetadata(
                        "desktop",
                        "Desktop",
                        "Chrome",
                        "macOS",
                        "203.0.113.42",
                        java.time.LocalDateTime.now()));
        Logger logger = (Logger) LoggerFactory.getLogger(ReissueController.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            assertThatThrownBy(() -> controller.reissue(request, response))
                    .isInstanceOfSatisfying(ForbiddenBusinessException.class, ex -> {
                        assertThat(ex.getStatus().value()).isEqualTo(403);
                        assertThat(ex.getCode()).isEqualTo("INVALID_REISSUE_ORIGIN");
                    });

            assertThat(appender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .singleElement()
                    .asString()
                    .contains("security_event=REFRESH_REISSUE_REJECT", "email=[REDACTED]", "ip=[REDACTED]")
                    .doesNotContain("203.0.113.42");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        verify(authSecurityMonitoringService).recordInvalidOrigin();
        verify(jwtUtil, never()).getTokenType(anyString());
    }

    @Test
    @DisplayName("허용된 Origin은 기존 재발급 검증 흐름으로 진행한다")
    void reissue_allowedOrigin_continuesToRefreshTokenValidation() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Origin", "http://localhost:5176");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(authSessionService.extractRefreshToken(request)).thenReturn(null);

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOf(BadRequestBusinessException.class);

        verify(authSecurityMonitoringService, never()).recordInvalidOrigin();
        verify(authSecurityMonitoringService).recordRefreshReissueReject("REFRESH_TOKEN_MISSING");
    }

    @Test
    @DisplayName("Origin과 Referer가 모두 없으면 재발급 검증 흐름으로 진행한다")
    void reissue_noOriginAndNoReferer_continues() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(authSessionService.extractRefreshToken(request)).thenReturn(null);

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOf(BadRequestBusinessException.class);

        verify(authSecurityMonitoringService, never()).recordInvalidOrigin();
    }

    @Test
    @DisplayName("Origin 없이 허용된 Referer만 있으면 진행한다")
    void reissue_allowedRefererOnly_continues() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Referer", "http://localhost:5176/mypage");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(authSessionService.extractRefreshToken(request)).thenReturn(null);

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOf(BadRequestBusinessException.class);

        verify(authSecurityMonitoringService, never()).recordInvalidOrigin();
    }

    @Test
    @DisplayName("Origin이 null이면 Referer가 허용돼도 차단한다")
    void reissue_nullOriginWithAllowedReferer_throwsForbidden() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Origin", "null");
        request.addHeader("Referer", "http://localhost:5176/mypage");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOfSatisfying(ForbiddenBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("INVALID_REISSUE_ORIGIN"));

        verify(authSecurityMonitoringService).recordInvalidOrigin();
    }

    @Test
    @DisplayName("허용되지 않은 Origin은 Referer가 허용돼도 차단한다")
    void reissue_invalidOriginWithAllowedReferer_throwsForbidden() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Origin", "http://evil.test");
        request.addHeader("Referer", "http://localhost:5176/mypage");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOfSatisfying(ForbiddenBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("INVALID_REISSUE_ORIGIN"));

        verify(authSecurityMonitoringService).recordInvalidOrigin();
    }

    @Test
    @DisplayName("Origin 없이 허용되지 않은 Referer만 있으면 차단한다")
    void reissue_disallowedRefererOnly_throwsForbidden() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Referer", "http://evil.test/mypage");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOfSatisfying(ForbiddenBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("INVALID_REISSUE_ORIGIN"));

        verify(authSecurityMonitoringService).recordInvalidOrigin();
    }

    @Test
    @DisplayName("userinfo가 붙은 URL은 실제 host 기준으로 허용 여부를 판단한다")
    void reissue_userInfoUrlWithAllowedHost_passesOriginCheck() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Referer", "https://user:pass@www.begabaseball.xyz/mypage");

        assertThatThrownBy(() -> controller.reissue(request, new MockHttpServletResponse()))
                .isInstanceOf(BadRequestBusinessException.class);

        verify(authSecurityMonitoringService, never()).recordInvalidOrigin();
        verify(authSecurityMonitoringService).recordRefreshReissueReject("REFRESH_TOKEN_MISSING");
    }

    @Test
    @DisplayName("허용 도메인을 userinfo에 넣은 다른 host는 차단한다")
    void reissue_userInfoSpoofingAllowedHost_throwsForbidden() {
        assertRejectsOrigin("https://www.begabaseball.xyz@evil.test");
    }

    @Test
    @DisplayName("기본 포트 :443을 명시한 Origin은 포트 없는 허용 항목과 일치하지 않는다")
    void reissue_explicitDefaultPort_throwsForbidden() {
        assertRejectsOrigin("https://www.begabaseball.xyz:443");
    }

    private void assertRejectsOrigin(String origin) {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Origin", origin);

        assertThatThrownBy(() -> controller.reissue(request, new MockHttpServletResponse()))
                .isInstanceOfSatisfying(ForbiddenBusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo("INVALID_REISSUE_ORIGIN"));

        verify(authSecurityMonitoringService).recordInvalidOrigin();
    }

    @Test
    @DisplayName("토큰 타입이 refresh가 아니면 예외를 던진다")
    void reissue_invalidTokenType_throwsBadRequest() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(authSessionService.extractRefreshToken(request)).thenReturn("some-token");
        when(jwtUtil.getTokenType("some-token")).thenReturn("access");

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOf(BadRequestBusinessException.class);

        verify(authSecurityMonitoringService).recordRefreshReissueReject("INVALID_REFRESH_TOKEN_TYPE");
    }

    @Test
    @DisplayName("만료된 토큰이면 예외를 던진다")
    void reissue_expiredToken_throwsBadRequest() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(authSessionService.extractRefreshToken(request)).thenReturn("expired-token");
        when(jwtUtil.getTokenType("expired-token")).thenReturn("refresh");
        when(jwtUtil.isExpired("expired-token")).thenReturn(true);
        when(refreshRepository.findAllByTokenDigest("expired-token")).thenReturn(List.of());

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOf(BadRequestBusinessException.class);

        verify(authSecurityMonitoringService).recordRefreshReissueReject("REFRESH_TOKEN_EXPIRED");
    }

    @Test
    @DisplayName("DB에 토큰이 없으면 예외를 던진다")
    void reissue_tokenNotInDb_throwsBadRequest() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(authSessionService.extractRefreshToken(request)).thenReturn("valid-token");
        when(jwtUtil.getTokenType("valid-token")).thenReturn("refresh");
        when(jwtUtil.isExpired("valid-token")).thenReturn(false);
        when(refreshRepository.findAllByTokenDigestForUpdate("valid-token")).thenReturn(List.of());
        when(refreshTokenReuseDetector.findReuseMarker("valid-token")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOf(BadRequestBusinessException.class);

        verify(authSecurityMonitoringService).recordRefreshReissueReject("REFRESH_TOKEN_NOT_FOUND");
    }

    @Test
    @DisplayName("재사용 토큰이면 세션 폐기 후 보안 경고 예외를 던진다")
    void reissue_reusedToken_revokesSessionsThenThrowsSecurityWarning() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(authSessionService.extractRefreshToken(request)).thenReturn("reused-token");
        when(jwtUtil.getTokenType("reused-token")).thenReturn("refresh");
        when(jwtUtil.isExpired("reused-token")).thenReturn(false);
        when(refreshRepository.findAllByTokenDigestForUpdate("reused-token")).thenReturn(List.of());
        when(refreshTokenReuseDetector.findReuseMarker("reused-token")).thenReturn(Optional.of(
                new RefreshTokenReuseDetector.ReuseMarker(42L, "session-42")));
        when(refreshTokenRevocationService.revokeSessionAfterReuse(42L, "session-42"))
                .thenReturn(new RefreshTokenRevocationService.RevokedRefreshSessions(42L, "user@test.com"));

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOfSatisfying(BadRequestBusinessException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo("REFRESH_TOKEN_REUSE_DETECTED");
                    assertThat(ex.getMessage()).contains("해당 세션만 종료했습니다");
                });

        verify(refreshTokenRevocationService).revokeSessionAfterReuse(42L, "session-42");
        verify(authSecurityMonitoringService).recordRefreshReissueReject("REFRESH_TOKEN_REUSE_DETECTED");
    }

    @Test
    @DisplayName("재사용 토큰 세션 폐기 실패는 503 fail-closed 예외를 던진다")
    void reissue_reusedTokenRevocationFailure_throwsServiceUnavailable() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(authSessionService.extractRefreshToken(request)).thenReturn("reused-token");
        when(jwtUtil.getTokenType("reused-token")).thenReturn("refresh");
        when(jwtUtil.isExpired("reused-token")).thenReturn(false);
        when(refreshRepository.findAllByTokenDigestForUpdate("reused-token")).thenReturn(List.of());
        when(refreshTokenReuseDetector.findReuseMarker("reused-token")).thenReturn(Optional.of(
                new RefreshTokenReuseDetector.ReuseMarker(42L, "session-42")));
        when(refreshTokenRevocationService.revokeSessionAfterReuse(42L, "session-42"))
                .thenThrow(new RefreshTokenRevokeFailedException());

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOfSatisfying(RefreshTokenRevokeFailedException.class, ex -> {
                    assertThat(ex.getStatus().value()).isEqualTo(503);
                    assertThat(ex.getCode()).isEqualTo("REFRESH_TOKEN_REVOKE_FAILED");
                    assertThat(ex.getMessage()).doesNotContain("모든 세션이 종료되었습니다");
                });

        verify(refreshTokenRevocationService).revokeSessionAfterReuse(42L, "session-42");
        verify(authSecurityMonitoringService).recordRefreshReissueReject("REFRESH_TOKEN_REVOKE_FAILED");
        verify(authSecurityMonitoringService, never()).recordRefreshReissueReject("REFRESH_TOKEN_REUSE_DETECTED");
    }

    @Test
    @DisplayName("비활성 유저면 예외를 던진다")
    void reissue_disabledUser_throwsUnauthorized() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        UserEntity user = mock(UserEntity.class);
        when(user.getId()).thenReturn(42L);
        when(user.isEnabled()).thenReturn(false);

        when(authSessionService.extractRefreshToken(request)).thenReturn("valid-token");
        when(jwtUtil.getTokenType("valid-token")).thenReturn("refresh");
        when(jwtUtil.getUserId("valid-token")).thenReturn(42L);
        when(jwtUtil.getTokenVersion("valid-token")).thenReturn(0);
        when(userRepository.findByIdForWrite(42L)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> controller.reissue(request, response))
                .isInstanceOf(InvalidAuthorException.class);
    }

    @Test
    @DisplayName("정상 재발급 시 200을 반환하고 쿠키를 설정한다")
    void reissue_happyPath_setsNewCookies() {
        ReissueController controller = createController();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        RefreshToken rt = mock(RefreshToken.class);
        when(rt.getEmail()).thenReturn("test@test.com");

        UserEntity user = mock(UserEntity.class);
        when(user.getId()).thenReturn(42L);
        when(user.getEmail()).thenReturn("test@test.com");
        when(user.getRole()).thenReturn("ROLE_USER");
        when(user.isEnabled()).thenReturn(true);
        when(user.isLocked()).thenReturn(false);
        when(user.getTokenVersion()).thenReturn(0);

        when(authSessionService.extractRefreshToken(request)).thenReturn("valid-token");
        when(jwtUtil.getTokenType("valid-token")).thenReturn("refresh");
        when(jwtUtil.isExpired("valid-token")).thenReturn(false);
        when(jwtUtil.getUserId("valid-token")).thenReturn(42L);
        when(jwtUtil.getTokenVersion("valid-token")).thenReturn(0);
        when(jwtUtil.getSessionId("valid-token")).thenReturn("session123");
        when(jwtUtil.getAccessTokenExpirationTime()).thenReturn(7200000L);
        when(jwtUtil.getRefreshTokenExpirationTime()).thenReturn(86400000L);
        when(jwtUtil.createJwt("test@test.com", "ROLE_USER", 42L, 7200000L, 0)).thenReturn("new-access");
        when(refreshRepository.findAllByTokenDigestForUpdate("valid-token")).thenReturn(List.of(rt));
        when(userRepository.findByIdForWrite(42L)).thenReturn(Optional.of(user));

        AuthSessionService.IssuedRefreshSession issued = new AuthSessionService.IssuedRefreshSession("new-refresh", "sess");
        when(authSessionService.rotateRefreshSession(eq(rt), eq("test@test.com"), eq("ROLE_USER"),
                eq(42L), eq(0), eq(request), eq("session123"))).thenReturn(issued);

        ResponseEntity<ApiResponse<Void>> result = controller.reissue(request, response);

        assertThat(result.getBody().isSuccess()).isTrue();
        assertThat(response.getHeaders("Set-Cookie"))
                .anySatisfy(header -> assertThat(header)
                        .startsWith("Authorization=new-access")
                        .contains("HttpOnly")
                        .contains("Path=/")
                        .contains("SameSite=Lax"))
                .anySatisfy(header -> assertThat(header)
                        .startsWith("Refresh=new-refresh")
                        .contains("HttpOnly")
                        .contains("Path=/")
                        .contains("SameSite=Lax"));
    }
}
