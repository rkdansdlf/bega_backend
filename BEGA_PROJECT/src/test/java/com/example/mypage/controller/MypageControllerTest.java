package com.example.mypage.controller;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.auth.entity.RefreshToken;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.RefreshRepository;
import com.example.auth.service.AccountSecurityService;
import com.example.auth.service.AuthSessionMetadataResolver;
import com.example.auth.service.AuthSessionService;
import com.example.auth.service.IdentityRefreshTokenDigestService;
import com.example.auth.service.PolicyConsentService;
import com.example.auth.service.RefreshTokenReuseDetector;
import com.example.auth.service.UserService;
import com.example.auth.util.AuthCookieUtil;
import com.example.auth.util.JWTUtil;
import com.example.common.dto.ApiResponse;
import com.example.common.exception.ConflictBusinessException;
import com.example.common.web.ClientIpResolver;
import com.example.mypage.dto.ChangePasswordRequest;
import com.example.mypage.dto.DeviceSessionDto;
import com.example.mypage.dto.UserProviderDto;
import com.example.profile.storage.service.ProfileImageService;
import jakarta.servlet.http.Cookie;
import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

@ExtendWith(MockitoExtension.class)
class MypageControllerTest {

    private static final String MAC_CHROME_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";
    private static final String WINDOWS_CHROME_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";

    @Mock
    private UserService userService;

    @Mock
    private JWTUtil jwtUtil;

    @Mock
    private ProfileImageService profileImageService;

    @Mock
    private RefreshRepository refreshRepository;

    @Mock
    private PolicyConsentService policyConsentService;

    @Mock
    private AccountSecurityService accountSecurityService;

    @Mock
    private ClientIpResolver clientIpResolver;

    @Mock
    private RefreshTokenReuseDetector refreshTokenReuseDetector;

    private AuthSessionService authSessionService;
    private MypageController controller;

    @BeforeEach
    void setUp() {
        authSessionService = new AuthSessionService(
                refreshRepository,
                jwtUtil,
                new AuthSessionMetadataResolver(clientIpResolver),
                refreshTokenReuseDetector,
                new IdentityRefreshTokenDigestService());
        lenient().when(clientIpResolver.resolveOrUnknown(any())).thenAnswer(invocation -> {
            MockHttpServletRequest request = (MockHttpServletRequest) invocation.getArgument(0);
            return request.getRemoteAddr() == null ? "unknown" : request.getRemoteAddr();
        });
        controller = new MypageController(
                userService,
                jwtUtil,
                profileImageService,
                new AuthCookieUtil(false),
                policyConsentService,
                accountSecurityService,
                authSessionService);
    }

    @Test
    void getMyProfile_doesNotWriteEmailToLogsAndKeepsItInResponse() {
        String email = "private-profile@example.test";
        UserEntity user = createUser(42L, email);
        when(userService.findUserById(42L)).thenReturn(user);
        when(policyConsentService.evaluatePolicyConsentStatus(42L))
                .thenReturn(new PolicyConsentService.PolicyConsentStatus(false, false, List.of(), null, null));

        Logger logger = (Logger) LoggerFactory.getLogger(MypageController.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            ResponseEntity<ApiResponse<com.example.mypage.dto.UserProfileDto>> response =
                    controller.getMyProfile(42L);

            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().getData().getEmail()).isEqualTo(email);
            assertThat(appender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(message -> message.contains(email));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void changePassword_expiresAuthCookiesAfterSuccess() {
        ChangePasswordRequest request = new ChangePasswordRequest();
        request.setCurrentPassword("current-password");
        request.setNewPassword("NewPassword1!");
        request.setConfirmPassword("NewPassword1!");

        ResponseEntity<ApiResponse<Void>> response = controller.changePassword(1L, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE))
                .anyMatch(header -> header.startsWith("Authorization=") && header.contains("Max-Age=0"));
        assertThat(response.getHeaders().get(HttpHeaders.SET_COOKIE))
                .anyMatch(header -> header.startsWith("Refresh=") && header.contains("Max-Age=0"));
        verify(userService).changePassword(1L, "current-password", "NewPassword1!");
    }

    @Test
    void getConnectedProviders_returnsProviderDtosForAuthenticatedUser() {
        UserEntity user = createUser(1L, "user@example.com");
        UserProviderDto googleProvider = UserProviderDto.builder()
                .provider("GOOGLE")
                .providerId("google-123")
                .email("google@example.com")
                .connectedAt("2026-06-12T12:00:00Z")
                .build();

        when(userService.findUserById(1L)).thenReturn(user);
        when(userService.getConnectedProviders(1L)).thenReturn(List.of(googleProvider));

        ResponseEntity<ApiResponse<List<UserProviderDto>>> response = controller.getConnectedProviders(1L);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().isSuccess()).isTrue();
        assertThat(response.getBody().getData()).isInstanceOf(List.class);

        List<?> providers = (List<?>) response.getBody().getData();
        assertThat(providers).hasSize(1);
        assertThat(providers.get(0)).isInstanceOf(UserProviderDto.class);
        UserProviderDto provider = (UserProviderDto) providers.get(0);
        assertThat(provider.getProvider()).isEqualTo("GOOGLE");
        assertThat(provider.getEmail()).isEqualTo("google@example.com");
    }

    @Test
    void unlinkProvider_delegatesToUserServiceForAuthenticatedUser() {
        UserEntity user = createUser(1L, "user@example.com");
        when(userService.findUserById(1L)).thenReturn(user);

        ResponseEntity<ApiResponse<Void>> response = controller.unlinkProvider(1L, "google");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().isSuccess()).isTrue();
        verify(userService).unlinkProvider(1L, "google");
    }

    @Test
    void getSessions_marksCurrentSessionUsingStableSessionIdWhenRefreshCookieIsStale() throws Exception {
        UserEntity user = createUser(1L, "user@example.com");
        RefreshToken currentSession = createRefreshToken(
                101L,
                "session-current",
                user.getEmail(),
                "db-refresh-current",
                "desktop",
                "Mac",
                "Chrome",
                "macOS",
                "127.0.0.1");
        RefreshToken otherSession = createRefreshToken(
                100L,
                "session-other",
                user.getEmail(),
                "db-refresh-other",
                "mobile",
                "iPhone",
                "Safari",
                "iOS",
                "198.51.100.20");
        MockHttpServletRequest request = buildRequest(MAC_CHROME_USER_AGENT, "stale-cookie", "127.0.0.1");

        when(userService.findUserById(1L)).thenReturn(user);
        when(refreshRepository.findActiveByEmailOrderByIdDesc(
                eq(user.getEmail()), any(LocalDateTime.class)))
                .thenReturn(List.of(otherSession, currentSession));
        when(jwtUtil.getSessionId("stale-cookie")).thenReturn("session-current");

        ResponseEntity<ApiResponse<List<DeviceSessionDto>>> response = controller.getSessions(1L, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getData()).isInstanceOf(List.class);

        List<?> sessions = (List<?>) response.getBody().getData();
        assertThat(sessions).hasSize(2);
        assertThat(readBooleanProperty(sessions.get(0), "isCurrent")).isTrue();
        assertThat(readStringProperty(sessions.get(0), "getId")).isEqualTo("session-current");
    }

    @Test
    void getSessions_excludesExpiredRefreshTokenSessions() throws Exception {
        UserEntity user = createUser(1L, "user@example.com");
        RefreshToken currentSession = createRefreshToken(
                101L,
                "session-current",
                user.getEmail(),
                "db-refresh-current",
                "desktop",
                "Mac",
                "Chrome",
                "macOS",
                "127.0.0.1");
        RefreshToken expiredSession = createRefreshToken(
                100L,
                "session-expired",
                user.getEmail(),
                "db-refresh-expired",
                "mobile",
                "iPhone",
                "Safari",
                "iOS",
                "198.51.100.20");
        expiredSession.setExpiryDate(LocalDateTime.now().minusMinutes(1));
        MockHttpServletRequest request = buildRequest(MAC_CHROME_USER_AGENT, "stale-cookie", "127.0.0.1");

        when(userService.findUserById(1L)).thenReturn(user);
        when(refreshRepository.findActiveByEmailOrderByIdDesc(
                eq(user.getEmail()), any(LocalDateTime.class)))
                .thenReturn(List.of(expiredSession, currentSession));
        when(jwtUtil.getSessionId("stale-cookie")).thenReturn("session-current");

        ResponseEntity<ApiResponse<List<DeviceSessionDto>>> response = controller.getSessions(1L, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getData()).isInstanceOf(List.class);

        List<?> sessions = (List<?>) response.getBody().getData();
        assertThat(sessions).hasSize(1);
        assertThat(readStringProperty(sessions.get(0), "getId")).isEqualTo("session-current");
        assertThat(readBooleanProperty(sessions.get(0), "isCurrent")).isTrue();
    }

    @Test
    void deleteSessions_deletesOnlyOtherSessionsWhenCurrentResolvedByStableSessionId() {
        UserEntity user = createUser(1L, "user@example.com");
        RefreshToken currentSession = createRefreshToken(
                101L,
                "session-current",
                user.getEmail(),
                "db-refresh-current",
                "desktop",
                "Mac",
                "Chrome",
                "macOS",
                "127.0.0.1");
        RefreshToken otherSession = createRefreshToken(
                200L,
                "session-other",
                user.getEmail(),
                "db-refresh-other",
                "mobile",
                "iPhone",
                "Safari",
                "iOS",
                "198.51.100.20");
        MockHttpServletRequest request = buildRequest(MAC_CHROME_USER_AGENT, "stale-cookie", "127.0.0.1");

        when(userService.findUserById(1L)).thenReturn(user);
        when(refreshRepository.findActiveByEmailAndSessionIdOrderByIdDesc(
                eq(user.getEmail()), eq("session-current"), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(List.of(currentSession));
        when(jwtUtil.getSessionId("stale-cookie")).thenReturn("session-current");
        when(refreshRepository.deleteActiveByEmailAndSessionIdNot(
                eq(user.getEmail()), eq("session-current"), any(LocalDateTime.class)))
                .thenReturn(1);

        ResponseEntity<ApiResponse<Void>> response = controller.deleteSessions(1L, true, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(refreshRepository).deleteActiveByEmailAndSessionIdNot(
                eq(user.getEmail()), eq("session-current"), any(LocalDateTime.class));
        verify(refreshRepository, never()).findActiveByEmailOrderByIdDesc(
                eq(user.getEmail()), any(LocalDateTime.class));
        verify(accountSecurityService).recordOtherSessionsRevoked(1L, 1);
    }

    @Test
    void deleteSession_doesNotLoadEveryActiveSessionBeforeRevokingOneSession() {
        UserEntity user = createUser(1L, "user@example.com");
        RefreshToken currentSession = createRefreshToken(
                101L,
                "session-current",
                user.getEmail(),
                "db-refresh-current",
                "desktop",
                "Mac",
                "Chrome",
                "macOS",
                "127.0.0.1");
        RefreshToken targetSession = createRefreshToken(
                200L,
                "session-other",
                user.getEmail(),
                "db-refresh-other",
                "mobile",
                "iPhone",
                "Safari",
                "iOS",
                "198.51.100.20");
        MockHttpServletRequest request = buildRequest(MAC_CHROME_USER_AGENT, "stale-cookie", "127.0.0.1");

        when(userService.findUserById(1L)).thenReturn(user);
        when(refreshRepository.findActiveByEmailAndSessionIdOrderByIdDesc(
                eq(user.getEmail()), eq("session-current"), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(List.of(currentSession));
        when(refreshRepository.findActiveByEmailAndSessionIdOrderByIdDesc(
                eq(user.getEmail()), eq("session-other"), any(LocalDateTime.class), any(Pageable.class)))
                .thenReturn(List.of(targetSession));
        when(jwtUtil.getSessionId("stale-cookie")).thenReturn("session-current");
        when(refreshRepository.deleteByEmailAndSessionId(user.getEmail(), "session-other")).thenReturn(1);

        ResponseEntity<ApiResponse<Void>> response = controller.deleteSession(1L, "session-other", request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(refreshRepository, never()).findActiveByEmailOrderByIdDesc(
                eq(user.getEmail()), any(LocalDateTime.class));
        verify(refreshRepository).deleteByEmailAndSessionId(user.getEmail(), "session-other");
        verify(accountSecurityService).recordSessionRevoked(1L, targetSession);
    }

    @Test
    void deleteSessions_returnsConflictWhenCurrentSessionCannotBeResolved() {
        UserEntity user = createUser(1L, "user@example.com");
        MockHttpServletRequest request = buildRequest(WINDOWS_CHROME_USER_AGENT, "stale-cookie", "203.0.113.10");

        when(userService.findUserById(1L)).thenReturn(user);
        when(jwtUtil.getSessionId("stale-cookie")).thenReturn("missing-session");

        assertThatThrownBy(() -> controller.deleteSessions(1L, true, request))
                .isInstanceOf(ConflictBusinessException.class)
                .hasMessageContaining("현재 세션을 확인하지 못해");
        verify(refreshRepository, never()).deleteAll(anyIterable());
        verify(refreshRepository, never()).deleteActiveByEmailAndSessionIdNot(
                anyString(), anyString(), any(LocalDateTime.class));
        verify(refreshRepository, never()).deleteActiveByEmailAndIdNot(
                anyString(), any(), any(LocalDateTime.class));
    }

    private UserEntity createUser(Long id, String email) {
        UserEntity user = new UserEntity();
        user.setId(id);
        user.setEmail(email);
        return user;
    }

    private RefreshToken createRefreshToken(
            Long id,
            String sessionId,
            String email,
            String token,
            String deviceType,
            String deviceLabel,
            String browser,
            String os,
            String ip) {
        RefreshToken refreshToken = new RefreshToken();
        refreshToken.setId(id);
        refreshToken.setSessionId(sessionId);
        refreshToken.setEmail(email);
        refreshToken.setTokenDigest(token);
        refreshToken.setDeviceType(deviceType);
        refreshToken.setDeviceLabel(deviceLabel);
        refreshToken.setBrowser(browser);
        refreshToken.setOs(os);
        refreshToken.setIp(ip);
        refreshToken.setLastSeenAt(LocalDateTime.now().minusMinutes(1));
        refreshToken.setExpiryDate(LocalDateTime.now().plusDays(7));
        return refreshToken;
    }

    private MockHttpServletRequest buildRequest(String userAgent, String refreshCookie, String remoteAddress) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("User-Agent", userAgent);
        request.setRemoteAddr(remoteAddress);
        request.setCookies(new Cookie("Refresh", refreshCookie));
        return request;
    }

    private boolean readBooleanProperty(Object target, String methodName) throws Exception {
        Method method = target.getClass().getMethod(methodName);
        return (boolean) method.invoke(target);
    }

    private String readStringProperty(Object target, String methodName) throws Exception {
        Method method = target.getClass().getMethod(methodName);
        Object value = method.invoke(target);
        return value == null ? null : value.toString();
    }
}
