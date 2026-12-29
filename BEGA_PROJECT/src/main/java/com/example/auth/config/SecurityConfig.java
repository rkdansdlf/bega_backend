package com.example.auth.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.authorization.AuthenticatedAuthorizationManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.util.StringUtils;

import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import com.example.ai.config.AiServiceSettings;
import com.example.ai.filter.AiProxyRequestLimitFilter;
import com.example.common.config.AllowedOriginResolver;
import com.example.auth.oauth2.CustomOAuth2UserService;
import com.example.auth.oauth2.CustomSuccessHandler;
import com.example.auth.oauth2.CookieAuthorizationRequestRepository;
import com.example.auth.filter.JWTFilter;
import com.example.auth.ratelimit.RateLimitFilter;
import com.example.auth.repository.UserRepository;
import com.example.auth.util.JWTUtil;
import com.example.auth.util.PasswordEncoderPolicy;
import com.example.cheerboard.filter.CheerPostRequestBodyLimitFilter;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.springframework.core.env.Environment;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

        private static final AuthenticatedAuthorizationManager<Object> AUTHENTICATED_AUTHORIZATION_MANAGER = AuthenticatedAuthorizationManager
                        .authenticated();

        // ========================================

        // 공개 엔드포인트 그룹 정의
        // ========================================

        /** 인증 관련 공개 엔드포인트 */
        private static final String[] PUBLIC_AUTH_ENDPOINTS = {
                        "/api/auth/login",
                        "/api/auth/signup",
                        "/api/auth/check-handle",
                        "/api/auth/policies/required",
                        "/api/auth/reissue",
                        "/api/auth/logout",
                        "/api/auth/password/reset/request",
                        "/api/auth/password/reset/confirm",
                        "/api/auth/account/deletion/recovery",
                        "/api/auth/account/deletion/recovery/info",
                        "/api/auth/password-reset/request",
                        "/api/auth/password-reset/confirm",
                        "/api/auth/oauth2/state/**",
                        "/api/auth/oauth2/email-challenge/**",
                        "/api/auth/email-verification/confirm",
                        "/api/auth/email-verification/resend",
                        "/oauth2/authorization/**",
                        "/login/oauth2/code/**",
                        "/login",
                        "/error"
        };

        /** 인증 필요 엔드포인트 (auth 하위 경로 일부) */
        private static final String[] PRIVATE_AUTH_ENDPOINTS = {
                        "/api/auth/mypage",
                        "/api/auth/logout/csrf",
                        "/api/auth/policies/consents",
                        "/api/auth/password",
                        "/api/auth/account",
                        "/api/auth/security-events",
                        "/api/auth/link-token",
                        "/api/auth/sessions",
                        "/api/auth/sessions/**",
                        "/api/auth/trusted-devices",
                        "/api/auth/trusted-devices/*",
                        "/api/auth/providers",
                        "/api/auth/providers/*"
        };

        /** 테스트 및 시스템 엔드포인트 */
        private static final String[] PUBLIC_SYSTEM_ENDPOINTS = {
                        "/actuator/health/readiness",
                        "/actuator/health/liveness"
        };

        /** 개발/로컬에서만 공개되는 시스템 엔드포인트 */
        private static final String[] DEV_LOCAL_PUBLIC_SYSTEM_ENDPOINTS = {
                        "/v3/api-docs/**",
                        "/swagger-ui/**",
                        "/swagger-ui.html"
        };

        /** 정확히 local 프로필만 활성화된 경우 익명 접근을 허용하는 테스트 엔드포인트 */
        private static final String[] EXACT_LOCAL_PUBLIC_SYSTEM_ENDPOINTS = {
                        "/api/test/**"
        };

        /** 조건부 공개 시스템 엔드포인트 */
        private static final String[] CONDITIONAL_PUBLIC_SYSTEM_ENDPOINTS = {
                        "/actuator/prometheus"
        };

        /** 공개 API 엔드포인트 (인증 불필요) */
        private static final String[] PUBLIC_API_ENDPOINTS = {
                        "/api/stadiums/**",
                        "/api/places/**",
                        "/api/teams/**",
                        "/api/games/**",
                        "/api/kbo/league-start-dates",
                        "/api/kbo/schedule/**",
                        "/api/kbo/rankings/**",
                        "/api/kbo/offseason/**",
                        "/api/home/**",
                        "/api/matches/**",
                        "/api/diary/public/**",
                        "/api/client-errors",
                        "/api/client-errors/feedback"
        };

        /** 공개 GET 요청 엔드포인트 */
        private static final String[] PUBLIC_GET_ENDPOINTS = {
                        "/api/cheer/posts",
                        "/api/cheer/posts/**",
                        "/api/cheer/user/**",
                        "/api/cheer/battle/recap",
                        "/api/users/profile/*",
                        "/api/diary/games",
                        "/api/diary/seat-views",
                        "/api/games/past",
                        "/api/predictions/ranking/current-season",
                        "/api/predictions/ranking/share/**",
                        "/api/users/profile/*/follow-counts",
                        "/api/users/profile/*/followers",
                        "/api/users/profile/*/following",
                        "/api/users/profile/*/activity-summary",
                        "/api/leaderboard",
                        "/api/leaderboard/hot-streaks",
                        "/api/leaderboard/recent-scores",
                        "/api/leaderboard/stats",
                        "/api/leaderboard/profile/*",
                        "/api/leaderboard/profile/*/rank",
                        "/api/leaderboard/achievements/rare",
                        "/api/reviews/host/*",
                        "/api/reviews/host/*/trust-summary"
        };

        /** 공개 파티 조회 엔드포인트 (my는 제외) */
        private static final String[] PUBLIC_PARTY_GET_ENDPOINTS = {
                        "/api/parties",
                        "/api/parties/search",
                        "/api/parties/search-terms/popular",
                        "/api/parties/status/*",
                        "/api/parties/profile/*",
                        "/api/parties/upcoming"
        };

        private static final String[] PUBLIC_PARTY_SEARCH_TERM_GET_ENDPOINTS = {
                        "/api/parties/search-terms/popular"
        };

        /** 관리자 전용 엔드포인트 */
        private static final String[] ADMIN_ENDPOINTS = {
                        "/api/admin/**",
                        "/admin/**",
                        "/dashboard",
                        "/dashboard/**"
        };

        /** AI 프록시 엔드포인트 (인증 필수) */
        private static final String[] ADMIN_AI_ENDPOINTS = {
                        "/api/ai/release-decision/**"
        };

        /** AI 프록시 엔드포인트 (인증 필수) */
        private static final String[] PRIVATE_AI_ENDPOINTS = {
                        "/api/ai/**"
        };

        // ========================================

        private final CustomOAuth2UserService customOAuth2UserService;
        private final CustomSuccessHandler customSuccessHandler;
        private final JWTUtil jwtUtil;
        private final CookieAuthorizationRequestRepository cookieauthorizationrequestRepository;
        private final com.example.auth.service.TokenBlacklistService tokenBlacklistService;
        private final UserRepository userRepository;
        private final com.example.auth.service.AuthSecurityMonitoringService authSecurityMonitoringService;
        private final Environment environment;
        private final AiServiceSettings aiServiceSettings;
        private final AllowedOriginResolver allowedOriginResolver;
        @org.springframework.beans.factory.annotation.Value("${app.ai.proxy.public-in-dev:false}")
        private boolean publicAiProxyInDevEnabled;
        @org.springframework.beans.factory.annotation.Value("${app.observability.public-prometheus-endpoint:false}")
        private boolean publicPrometheusEndpointEnabled;
        @org.springframework.beans.factory.annotation.Value("${app.frontend.url:http://localhost:5176}")
        private String frontendUrl;
        @org.springframework.beans.factory.annotation.Value("${app.auth.reject-legacy-access-tokens:true}")
        private boolean rejectLegacyAccessTokens;

        public SecurityConfig(CustomOAuth2UserService customOAuth2UserService,
                        CustomSuccessHandler customSuccessHandler, JWTUtil jwtUtil,
                        CookieAuthorizationRequestRepository cookieauthorizationrequestRepository,
                        com.example.auth.service.TokenBlacklistService tokenBlacklistService,
                        UserRepository userRepository,
                        com.example.auth.service.AuthSecurityMonitoringService authSecurityMonitoringService,
                        Environment environment,
                        AiServiceSettings aiServiceSettings,
                        AllowedOriginResolver allowedOriginResolver) {

                this.customOAuth2UserService = customOAuth2UserService;
                this.customSuccessHandler = customSuccessHandler;
                this.jwtUtil = jwtUtil;
                this.cookieauthorizationrequestRepository = cookieauthorizationrequestRepository;
                this.tokenBlacklistService = tokenBlacklistService;
                this.userRepository = userRepository;
                this.authSecurityMonitoringService = authSecurityMonitoringService;
                this.environment = environment;
                this.aiServiceSettings = aiServiceSettings;
                this.allowedOriginResolver = allowedOriginResolver;
        }

        private boolean isDevOrLocalProfile() {
                return Arrays.stream(environment.getActiveProfiles())
                                .anyMatch(profile -> "dev".equalsIgnoreCase(profile)
                                                || "dev-adb".equalsIgnoreCase(profile)
                                                || "local".equalsIgnoreCase(profile));
        }

        private boolean isExactLocalProfile() {
                String[] activeProfiles = environment.getActiveProfiles();
                return activeProfiles.length == 1 && "local".equals(activeProfiles[0]);
        }

        boolean isProdProfile() {
                return Arrays.stream(environment.getActiveProfiles())
                                .anyMatch(profile -> "prod".equalsIgnoreCase(profile));
        }

        /**
         * [Security Fix - High #3] Content Security Policy 정책.
         * Kakao Maps/OAuth, Google OAuth, OCI Object Storage 이미지를 허용한다.
         * prod에서는 inline script와 unsafe-eval을 허용하지 않는다.
         */
        String buildContentSecurityPolicy() {
                String scriptPolicy = isProdProfile()
                                ? "script-src 'self' "
                                                + "https://dapi.kakao.com https://t1.daumcdn.net "
                                                + "https://accounts.google.com https://apis.google.com"
                                : "script-src 'self' 'unsafe-inline' 'unsafe-eval' "
                                                + "https://dapi.kakao.com https://t1.daumcdn.net "
                                                + "https://accounts.google.com https://apis.google.com";
                return String.join("; ",
                                "default-src 'self'",
                                scriptPolicy,
                                "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com",
                                "font-src 'self' data: https://fonts.gstatic.com",
                                "img-src 'self' data: blob: https:",
                                "connect-src 'self' https://dapi.kakao.com https://*.kakao.com "
                                                + "https://accounts.google.com https://kauth.kakao.com "
                                                + "https://kapi.kakao.com wss: https:",
                                "frame-src 'self' https://accounts.google.com https://*.kakao.com",
                                "object-src 'none'",
                                "base-uri 'self'",
                                "form-action 'self'",
                                "frame-ancestors 'none'");
        }

        String[] publicSystemEndpoints() {
                boolean devOrLocalProfile = isDevOrLocalProfile();
                int conditionalLength = devOrLocalProfile || shouldExposePrometheusEndpointPublicly()
                                ? CONDITIONAL_PUBLIC_SYSTEM_ENDPOINTS.length
                                : 0;
                String[] profileEndpoints = devOrLocalProfile
                                ? DEV_LOCAL_PUBLIC_SYSTEM_ENDPOINTS
                                : new String[0];
                String[] localOnlyEndpoints = isExactLocalProfile()
                                ? EXACT_LOCAL_PUBLIC_SYSTEM_ENDPOINTS
                                : new String[0];
                String[] environmentEndpoints = mergeEndpoints(
                                profileEndpoints,
                                localOnlyEndpoints,
                                localOnlyEndpoints.length);
                String[] conditionalEndpoints = mergeEndpoints(
                                environmentEndpoints,
                                CONDITIONAL_PUBLIC_SYSTEM_ENDPOINTS,
                                conditionalLength);
                return mergeEndpoints(PUBLIC_SYSTEM_ENDPOINTS, conditionalEndpoints, conditionalEndpoints.length);
        }

        boolean allowUnauthenticatedAiProxy() {
                return publicAiProxyInDevEnabled && isDevOrLocalProfile();
        }

        boolean shouldExposePrometheusEndpointPublicly() {
                return publicPrometheusEndpointEnabled;
        }

        private String[] mergeEndpoints(String[] baseEndpoints, String[] extraEndpoints, int extraLength) {
                String[] merged = Arrays.copyOf(baseEndpoints, baseEndpoints.length + extraLength);
                if (extraLength > 0) {
                        System.arraycopy(extraEndpoints, 0, merged, baseEndpoints.length, extraLength);
                }
                return merged;
        }

        boolean isAuthenticatedPrincipal(Authentication authentication, Object object) {
                if (authentication == null) {
                        return false;
                }

                AuthorizationResult decision = AUTHENTICATED_AUTHORIZATION_MANAGER.authorize(() -> authentication,
                                object);
                return decision != null && decision.isGranted();
        }

        boolean hasValidAiProxyInternalToken(Object object) {
                if (!isDevOrLocalProfile()) {
                        return false;
                }
                if (!(object instanceof RequestAuthorizationContext requestContext)) {
                        return false;
                }

                HttpServletRequest request = requestContext.getRequest();
                if (request == null) {
                        return false;
                }

                String expectedToken = aiServiceSettings.getResolvedInternalToken();
                String providedToken = request.getHeader("X-Internal-Api-Key");
                if (!StringUtils.hasText(expectedToken) || !StringUtils.hasText(providedToken)) {
                        return false;
                }

                return expectedToken.trim().equals(providedToken.trim());
        }

        @Bean
        public AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception {
                return configuration.getAuthenticationManager();
        }

        /**
         * [Security Fix - Critical #2]
         * OWASP Password Storage Cheat Sheet 권고에 따라 Argon2id를 기본 해시로 사용.
         *
         * - 신규 비밀번호는 모두 {argon2} prefix로 저장.
         * - 기존 $2a$10 BCrypt 해시는 DB migration을 통해 {bcrypt} prefix가 부여되며,
         *   {@link PasswordEncoder#upgradeEncoding(String)}으로 로그인 성공 시 자동 업그레이드된다.
         * - Argon2 파라미터는 Spring Security 5.8 기본값 (m=16384KiB, t=2, p=1).
         */
        @Bean
        public PasswordEncoder passwordEncoder() {
                return createPasswordEncoder();
        }

        static PasswordEncoder createPasswordEncoder() {
                String idForEncode = "argon2";
                java.util.Map<String, PasswordEncoder> encoders = new java.util.HashMap<>();
                encoders.put("argon2", Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8());
                encoders.put("bcrypt", new BCryptPasswordEncoder(PasswordEncoderPolicy.DEFAULT_BCRYPT_STRENGTH));
                return new DelegatingPasswordEncoder(idForEncode, encoders);
        }

        /**
         * 역할 계층 설정: SUPER_ADMIN > ADMIN > USER
         * SUPER_ADMIN은 모든 권한을 가지며, 권한 관리 기능에 접근할 수 있습니다.
         * ADMIN은 일반 관리 기능에 접근할 수 있습니다.
         */
        @Bean
        public org.springframework.security.access.hierarchicalroles.RoleHierarchy roleHierarchy() {
                return org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl
                                .withDefaultRolePrefix()
                                .role("SUPER_ADMIN").implies("ADMIN")
                                .role("ADMIN").implies("USER")
                                .build();
        }

        // CORS Configuration Source Bean 정의
        @Bean
        public CorsConfigurationSource corsConfigurationSource() {
                CorsConfiguration configuration = new CorsConfiguration();

                configuration.setAllowedOriginPatterns(
                                allowedOriginResolver.resolve());
                configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
                configuration.setAllowedHeaders(List.of(
                                "Authorization",
                                "Content-Type",
                                "Accept",
                                "Origin",
                                "X-Requested-With",
                                "X-XSRF-TOKEN",
                                "X-AI-Event-Version"));
                configuration.setAllowCredentials(true);
                configuration.setMaxAge(3600L);

                // Do not expose Set-Cookie or Authorization to browser JavaScript.
                // Cookies are set by the browser from credentialed CORS responses.
                configuration.setExposedHeaders(List.of(
                                "Content-Disposition",
                                "X-AI-Event-Version",
                                "Retry-After"));

                UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
                source.registerCorsConfiguration("/**", configuration);

                return source;
        }

        @Bean
        public JWTFilter jwtFilter() {
                List<String> origins = allowedOriginResolver.resolve();
                return new JWTFilter(
                                jwtUtil,
                                origins,
                                tokenBlacklistService,
                                userRepository,
                                authSecurityMonitoringService,
                                rejectLegacyAccessTokens);
        }

        @Bean
        public FilterRegistrationBean<AiProxyRequestLimitFilter> aiProxyRequestLimitFilterRegistration(
                        AiProxyRequestLimitFilter filter) {
                FilterRegistrationBean<AiProxyRequestLimitFilter> registration = new FilterRegistrationBean<>(filter);
                registration.setEnabled(false);
                return registration;
        }

        @Bean
        public FilterRegistrationBean<CheerPostRequestBodyLimitFilter> cheerPostRequestBodyLimitFilterRegistration(
                        CheerPostRequestBodyLimitFilter filter) {
                FilterRegistrationBean<CheerPostRequestBodyLimitFilter> registration = new FilterRegistrationBean<>(filter);
                registration.setEnabled(false);
                return registration;
        }

        @Bean
        public FilterRegistrationBean<RateLimitFilter> rateLimitFilterRegistration(RateLimitFilter filter) {
                FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(filter);
                registration.setEnabled(false);
                return registration;
        }

        @Bean
        public SecurityFilterChain filterChain(
                        HttpSecurity http,
                        JWTFilter jwtFilter,
                        RateLimitFilter rateLimitFilter,
                        AiProxyRequestLimitFilter aiProxyRequestLimitFilter,
                        CheerPostRequestBodyLimitFilter cheerPostRequestBodyLimitFilter) throws Exception {
                final boolean publicAiProxyInDev = allowUnauthenticatedAiProxy();

                // CORS 활성화 및 CSRF 비활성화 (JWT 토큰 기반 인증이므로 CSRF 비활성화)
                http
                                .cors((cors) -> cors.configurationSource(corsConfigurationSource()));

                http
                                .csrf((auth) -> auth.disable());

                // 보안 HTTP 헤더 설정
                http
                                .headers((headers) -> {
                                        headers.frameOptions(frame -> frame.deny())
                                                        .contentTypeOptions(org.springframework.security.config.Customizer
                                                                        .withDefaults())
                                                        .xssProtection(org.springframework.security.config.Customizer
                                                                        .withDefaults())
                                                        .referrerPolicy(referrer -> referrer.policy(
                                                                        org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                                                        .permissionsPolicyHeader(permissions -> permissions.policy(
                                                                        "camera=(), microphone=(), geolocation=(), payment=()"))
                                                        .addHeaderWriter(new StaticHeadersWriter(
                                                                        "Cross-Origin-Opener-Policy", "same-origin"))
                                                        .addHeaderWriter(new StaticHeadersWriter(
                                                                        "Cross-Origin-Resource-Policy", "same-origin"));
                                        if (isProdProfile()) {
                                                headers.httpStrictTransportSecurity(hsts -> hsts
                                                                .includeSubDomains(true)
                                                                .maxAgeInSeconds(31536000));
                                        }
                                        // [Security Fix - High #3] Content Security Policy (A05).
                                        // prod: enforce, dev/local: Report-Only (리포트만 수집, 차단 안 함).
                                        String cspPolicy = buildContentSecurityPolicy();
                                        if (isProdProfile()) {
                                                headers.contentSecurityPolicy(csp -> csp.policyDirectives(cspPolicy));
                                        } else {
                                                headers.contentSecurityPolicy(csp -> csp.policyDirectives(cspPolicy)
                                                                .reportOnly());
                                        }
                                });

                // From 로그인 방식 disable
                http
                                .formLogin((auth) -> auth.disable());

                // HTTP Basic 인증 방식 disable
                http
                                .httpBasic((auth) -> auth.disable());

                // [Security Fix - High #1] Rate Limiting 필터는 JWTFilter보다 먼저 실행.
                // JWTFilter는 Spring Security에 등록된 순서가 없어 기준으로 사용할 수 없으므로
                // 동일하게 UsernamePasswordAuthenticationFilter 앞에 배치하되,
                // 등록 순서로 AI/cheer payload limit → RateLimit → JWT 순서를 보장.
                http
                                .addFilterBefore(aiProxyRequestLimitFilter, UsernamePasswordAuthenticationFilter.class);

                http
                                .addFilterBefore(cheerPostRequestBodyLimitFilter,
                                                UsernamePasswordAuthenticationFilter.class);

                http
                                .addFilterBefore(rateLimitFilter, UsernamePasswordAuthenticationFilter.class);

                // 인자로 받은 jwtFilter를 사용
                http
                                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);

                // OAuth2 설정
                http
                                .oauth2Login((oauth2) -> oauth2
                                                .userInfoEndpoint((userInfoEndpointConfig) -> userInfoEndpointConfig
                                                                .userService(customOAuth2UserService))
                                                .successHandler(customSuccessHandler)
                                                .failureHandler((request, response, exception) -> {
                                                        Object oauth2CookieError = request.getAttribute(
                                                                        CookieAuthorizationRequestRepository.OAUTH2_COOKIE_ERROR_ATTRIBUTE);
                                                        cookieauthorizationrequestRepository
                                                                        .removeAuthorizationRequestCookies(
                                                                                        request, response);
                                                        if (oauth2CookieError instanceof String) {
                                                                redirectToFrontendLogin(response, "invalid_oauth2_request");
                                                                return;
                                                        }

                                                        String errorMessage = sanitizeOAuth2FailureCode(exception);
                                                        Object challengeId = request.getAttribute(
                                                                        CustomOAuth2UserService.OAUTH_EMAIL_CHALLENGE_ID_ATTRIBUTE);
                                                        redirectToFrontendLogin(
                                                                        response,
                                                                        errorMessage,
                                                                        challengeId instanceof String value ? value : null);
                                                })
                                                .authorizationEndpoint(authorization -> authorization
                                                                .authorizationRequestRepository(
                                                                                cookieauthorizationrequestRepository)));

                // ========================================
                // 경로별 인가 설정 (그룹화된 상수 사용)
                // ========================================
                http
                                .authorizeHttpRequests((auth) -> auth
                                                .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR)
                                                .permitAll()
                                                // 1. OPTIONS 요청 허용 (CORS Preflight)
                                                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()

                                                // 2. 인증 관련 공개 엔드포인트
                                                .requestMatchers(PUBLIC_AUTH_ENDPOINTS).permitAll()

                                                // 3. 시스템/테스트 엔드포인트
                                                .requestMatchers(publicSystemEndpoints()).permitAll()
                                                // /api/test/**는 위의 정확한 local 프로필 예외 외에는 인증 필요.
                                                .requestMatchers("/api/test/**").authenticated()
                                                .requestMatchers("/actuator/**").hasAnyRole("ADMIN", "SUPER_ADMIN")

                                                // 4. 관리자 전용 엔드포인트
                                                .requestMatchers(ADMIN_ENDPOINTS).hasAnyRole("ADMIN", "SUPER_ADMIN")
                                                .requestMatchers(ADMIN_AI_ENDPOINTS).hasAnyRole("ADMIN",
                                                                "SUPER_ADMIN")

                                                // 5. 인증 필수 엔드포인트 (순서 중요: 구체적 경로 먼저)
                                                .requestMatchers(PRIVATE_AUTH_ENDPOINTS).authenticated()
                                                .requestMatchers(PRIVATE_AI_ENDPOINTS)
                                                .access((authentication, object) -> {
                                                        boolean authenticated = isAuthenticatedPrincipal(
                                                                        authentication.get(),
                                                                        object);
                                                        boolean internalTokenAuthorized = hasValidAiProxyInternalToken(
                                                                        object);
                                                        return new AuthorizationDecision(
                                                                        publicAiProxyInDev || authenticated
                                                                                        || internalTokenAuthorized);
                                                })
                                                .requestMatchers(HttpMethod.GET, "/api/parties/my").authenticated()
                                                .requestMatchers(HttpMethod.GET, "/api/cheer/posts/following")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.GET, "/api/diary/games").permitAll()
                                                .requestMatchers(HttpMethod.GET, "/api/diary/seat-views").permitAll()
                                                .requestMatchers("/api/diary/**").authenticated()
                                                .requestMatchers(HttpMethod.POST, "/api/predictions/vote")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.GET, "/api/predictions/status/**")
                                                .permitAll()
                                                .requestMatchers(HttpMethod.GET, "/api/predictions/bootstrap")
                                                .permitAll()
                                                .requestMatchers(HttpMethod.GET, "/api/predictions/ranking/current-season")
                                                .permitAll()
                                                .requestMatchers(HttpMethod.GET, "/api/predictions/ranking/share/**")
                                                .permitAll()
                                                .requestMatchers("/api/predictions/**").authenticated()

                                                // 6. 공개 GET 요청 엔드포인트
                                                .requestMatchers(HttpMethod.GET, PUBLIC_GET_ENDPOINTS).permitAll()
                                                .requestMatchers(HttpMethod.GET, PUBLIC_PARTY_GET_ENDPOINTS).permitAll()
                                                .requestMatchers(HttpMethod.GET, PUBLIC_PARTY_SEARCH_TERM_GET_ENDPOINTS)
                                                .permitAll()
                                                .requestMatchers(HttpMethod.POST, "/api/parties/search-terms")
                                                .authenticated()

                                                // 7. 공개 API 엔드포인트 (구체적 인증 경로 먼저, 와일드카드 이전)
                                                .requestMatchers(HttpMethod.POST, "/api/stadiums/*/favorite")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.DELETE, "/api/stadiums/*/favorite")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.GET, "/api/stadiums/favorites")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.POST, "/api/parties/*/favorite")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.DELETE, "/api/parties/*/favorite")
                                                .authenticated()
                                                .requestMatchers(HttpMethod.GET, "/api/home/favorite-team-focus")
                                                .authenticated()
                                                .requestMatchers(PUBLIC_API_ENDPOINTS).permitAll()

                                                // 8. 나머지 모든 요청은 인증 필요
                                                .anyRequest().authenticated())

                                // 302 리다이렉션 방지: 인증 실패 시 /login으로 리다이렉트 대신 401 응답 반환
                                .exceptionHandling((exceptionHandling) -> exceptionHandling
                                                .authenticationEntryPoint((request, response, authException) -> {
                                                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                                                        response.setContentType("application/json;charset=UTF-8");

                                                        boolean invalidAuthor = Boolean.TRUE
                                                                        .equals(request.getAttribute("INVALID_AUTHOR"));
                                                        String errorCode = invalidAuthor ? "INVALID_AUTHOR"
                                                                        : "UNAUTHORIZED";
                                                        String message = invalidAuthor
                                                                        ? "인증된 사용자의 계정이 유효하지 않습니다. 다시 로그인해 주세요."
                                                                        : "인증이 필요합니다.";

                                                        String jsonResponse = String.format(
                                                                        "{\"success\":false,\"code\":\"%s\",\"message\":\"%s\",\"error\":\"Unauthorized\"}",
                                                                        errorCode,
                                                                        message.replace("\"", "\\\""));
                                                        response.getWriter().write(jsonResponse);
                                                }));

                // jwt 기반 인증처리니 세션을 stateless로 설정
                http
                                .sessionManagement((session) -> session
                                                .sessionCreationPolicy(SessionCreationPolicy.STATELESS));

                return http.build();
        }

        private void redirectToFrontendLogin(HttpServletResponse response, String errorCode) throws java.io.IOException {
                redirectToFrontendLogin(response, errorCode, null);
        }

        private void redirectToFrontendLogin(
                        HttpServletResponse response,
                        String errorCode,
                        String challengeId) throws java.io.IOException {
                String encoded = URLEncoder.encode(
                                errorCode == null ? "oauth2_auth_failed" : errorCode,
                                StandardCharsets.UTF_8);
                String redirect = frontendUrl + "/login?error=" + encoded;
                if (challengeId != null && !challengeId.isBlank()) {
                        redirect += "&challengeId=" + URLEncoder.encode(challengeId, StandardCharsets.UTF_8);
                }
                response.sendRedirect(redirect);
        }

        private String sanitizeOAuth2FailureCode(Exception exception) {
                String message = exception != null && exception.getMessage() != null
                                ? exception.getMessage().trim()
                                : "";
                if (message.isEmpty()) {
                        return "oauth2_auth_failed";
                }
                if (message.startsWith("KAKAO_")
                                || message.startsWith("NAVER_")
                                || message.startsWith("GOOGLE_")) {
                        return message;
                }
                if (message.equals(com.example.auth.service.OAuth2StateService.ERROR_CODE_STATE_STORE_UNAVAILABLE)) {
                        return message;
                }
                if ("oauth2_provider_payload_invalid".equals(message)) {
                        return message;
                }
                if ("oauth2_account_not_eligible".equals(message)) {
                        return message;
                }
                if ("manual_link_required".equals(message)) {
                        return message;
                }
                if ("oauth2_email_verification_required".equals(message)) {
                        return message;
                }
                if ("oauth2_email_required".equals(message)) {
                        return message;
                }
                if (CustomOAuth2UserService.OAUTH2_EMAIL_CHALLENGE_RATE_LIMITED.equals(message)
                                || CustomOAuth2UserService.OAUTH2_EMAIL_CHALLENGE_UNAVAILABLE.equals(message)) {
                        return message;
                }
                if ("oauth2_link_conflict".equals(message)
                                || "oauth2_link_requires_unlink".equals(message)
                                || "oauth2_link_replayed".equals(message)
                                || "oauth2_link_session_expired".equals(message)
                                || "oauth2_link_failed".equals(message)) {
                        return message;
                }
                if (message.contains("계정 연동 세션이 만료")) {
                        return "oauth2_link_session_expired";
                }
                if (message.contains("계정 연동 실패")) {
                        return "oauth2_link_failed";
                }
                return "oauth2_auth_failed";
        }
}
