package com.example.auth.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Locale;
import java.util.regex.Pattern;
import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.example.auth.dto.UserDto;
import com.example.auth.dto.SignupDto;
import com.example.mypage.dto.UserProfileDto;
import com.example.auth.entity.UserEntity;
import com.example.auth.util.JWTUtil;
import com.example.auth.util.AccountStatusUtil;
import com.example.auth.util.PasswordEncoderPolicy;
import com.example.auth.repository.UserRepository;
import com.example.auth.repository.UserBlockRepository;
import com.example.auth.repository.UserFollowRepository;
import com.example.kbo.repository.TeamRepository;
import com.example.auth.repository.RefreshRepository;

import com.example.common.exception.UserNotFoundException;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.InvalidCredentialsException;

import com.example.profile.storage.service.ProfileImageService;
import com.example.media.service.MediaLinkService;

@Service
public class UserService {

    private static final int USER_HANDLE_LOOKUP_BATCH_SIZE = 900;
    private static final Logger log = LoggerFactory.getLogger(UserService.class);
    static final ZoneId DAILY_BONUS_ZONE = ZoneId.of("Asia/Seoul");
    private static final int DAILY_LOGIN_BONUS_POINTS = 5;
    private static final Pattern BCRYPT_HASH_PATTERN = Pattern.compile(
            "^\\$2[aby]\\$(\\d{2})\\$[./A-Za-z0-9]{53}$");

    private final UserRepository userRepository;
    private final RefreshRepository refreshRepository;
    private final PasswordEncoder passwordEncoder;
    private final JWTUtil jwtUtil;

    // [Security Fix - Critical #3] 타이밍 공격 방지용 더미 해시.
    // 존재하지 않는 이메일 요청도 비밀번호 비교 연산을 수행해 응답 시간을 평탄화한다.
    // Argon2id encoded format이어야 DelegatingPasswordEncoder가 matches()를 정상 호출한다.
    // 비어있는 문자열을 argon2로 해시한 고정값(빌드 타임에 계산해 하드코딩하지 않고 필드 초기화로 처리).
    private static final String DUMMY_PASSWORD_HASH_SEED = "__never_match_placeholder__";
    private final String dummyPasswordHash;
    private final Map<Integer, String> dummyBcryptPasswordHashes;

    // Generate supported BCrypt dummy hashes once per JVM, not once per service instance.
    private static final class DummyBcryptPasswordHashes {
        private static final Map<Integer, String> VALUE = Map.of(
                PasswordEncoderPolicy.MIGRATED_BCRYPT_STRENGTH,
                encode(PasswordEncoderPolicy.MIGRATED_BCRYPT_STRENGTH),
                PasswordEncoderPolicy.DEFAULT_BCRYPT_STRENGTH,
                encode(PasswordEncoderPolicy.DEFAULT_BCRYPT_STRENGTH));

        private static String encode(int strength) {
            return "{bcrypt}" + new BCryptPasswordEncoder(strength).encode(DUMMY_PASSWORD_HASH_SEED);
        }
    }

    private final AccountDeletionService accountDeletionService;
    private final AccountSecurityService accountSecurityService;
    private final AuthSessionService authSessionService;
    private final LoginAttemptService loginAttemptService;
    private final UserRegistrationService userRegistrationService;
    private final UserProfileService userProfileService;
    private final MissingLoginEmailCache missingLoginEmailCache = new MissingLoginEmailCache();

    // Issue #48: 이메일 회원가입 계정은 인증 완료 전 비밀번호 로그인을 막는다.
    // 롤백 스위치: APP_AUTH_EMAIL_VERIFICATION_REQUIRED=false
    // 기본값 false: 프론트 인증 화면이 배포될 때 env 로 켠다.
    @org.springframework.beans.factory.annotation.Value("${app.auth.email-verification.required:false}")
    private boolean emailVerificationRequired = false;

    public UserService(UserRepository userRepository,
            TeamRepository teamRepository,
            RefreshRepository refreshRepository,
            UserFollowRepository userFollowRepository,
            UserBlockRepository userBlockRepository,
            com.example.auth.repository.UserProviderRepository userProviderRepository,
            PasswordEncoder passwordEncoder,
            JWTUtil jwtUtil,
            ProfileImageService profileImageService,
            MediaLinkService mediaLinkService,
            AccountDeletionService accountDeletionService,
            AccountSecurityService accountSecurityService,
            AuthSessionService authSessionService,
            LoginAttemptService loginAttemptService) {
        this(userRepository,
                teamRepository,
                refreshRepository,
                userFollowRepository,
                userBlockRepository,
                userProviderRepository,
                passwordEncoder,
                jwtUtil,
                profileImageService,
                mediaLinkService,
                accountDeletionService,
                accountSecurityService,
                authSessionService,
                loginAttemptService,
                null,
                null);
    }

    @Autowired
    public UserService(UserRepository userRepository,
            TeamRepository teamRepository,
            RefreshRepository refreshRepository,
            UserFollowRepository userFollowRepository,
            UserBlockRepository userBlockRepository,
            com.example.auth.repository.UserProviderRepository userProviderRepository,
            PasswordEncoder passwordEncoder,
            JWTUtil jwtUtil,
            ProfileImageService profileImageService,
            MediaLinkService mediaLinkService,
            AccountDeletionService accountDeletionService,
            AccountSecurityService accountSecurityService,
            AuthSessionService authSessionService,
            LoginAttemptService loginAttemptService,
            @Nullable UserRegistrationService userRegistrationService,
            @Nullable UserProfileService userProfileService) {
        this.userRepository = userRepository;
        this.refreshRepository = refreshRepository;
        this.passwordEncoder = passwordEncoder;
        this.dummyPasswordHash = passwordEncoder.encode(DUMMY_PASSWORD_HASH_SEED);
        this.dummyBcryptPasswordHashes = DummyBcryptPasswordHashes.VALUE;
        this.jwtUtil = jwtUtil;
        this.accountDeletionService = accountDeletionService;
        this.accountSecurityService = accountSecurityService;
        this.authSessionService = authSessionService;
        this.loginAttemptService = loginAttemptService;
        this.userRegistrationService = userRegistrationService != null
                ? userRegistrationService
                : new UserRegistrationService(userRepository, teamRepository, passwordEncoder);
        this.userProfileService = userProfileService != null
                ? userProfileService
                : new UserProfileService(
                        userRepository,
                        teamRepository,
                        userFollowRepository,
                        userBlockRepository,
                        userProviderRepository,
                        profileImageService,
                        mediaLinkService,
                        accountSecurityService);
    }

    public JWTUtil getJWTUtil() {
        return jwtUtil;
    }

    /**
     * 회원가입
     */
    @Transactional
    public UserEntity saveUser(@NonNull SignupDto signupDto) {
        return userRegistrationService.saveUser(signupDto, this::evictMissingLoginEmail);
    }

    /**
     * 회원가입 메인 로직
     */
    @Transactional
    public void signUp(@NonNull UserDto userDto) {
        userRegistrationService.signUp(userDto, this::evictMissingLoginEmail);
    }

    /**
     * 핸들 유효성 검증 및 정규화
     */
    public String validateAndNormalizeHandle(String handle) {
        return userRegistrationService.validateAndNormalizeHandle(handle);
    }

    @Transactional(readOnly = true)
    public com.example.auth.dto.AvailabilityCheckResponseDto checkHandleAvailability(String handle) {
        return userRegistrationService.checkHandleAvailability(handle);
    }

    @Transactional(readOnly = true)
    public com.example.auth.dto.AvailabilityCheckResponseDto checkEmailAvailability(String email) {
        return userRegistrationService.checkEmailAvailability(email);
    }

    public String validateAndNormalizeEmail(String email) {
        return userRegistrationService.validateAndNormalizeEmail(email);
    }

    /**
     * 로그인 인증 및 JWT 토큰 생성
     */
    public record LoginResult(
            String accessToken,
            String refreshToken,
            Map<String, Object> profileData) {
    }

    @Transactional
    public LoginResult authenticateAndGetToken(String email, String password) {
        return authenticateAndGetToken(email, password, null);
    }

    @Transactional
    public LoginResult authenticateAndGetToken(String email, String password, HttpServletRequest request) {
        return authenticateAndGetToken(email, password, null, request);
    }

    @Transactional
    public LoginResult authenticateAndGetToken(
            String email,
            String password,
            String captchaToken,
            HttpServletRequest request) {
        // [Security Fix - Critical #3] User Enumeration 방지:
        // - 실패 인증은 Argon2와 지원하는 BCrypt work factor의 검증량을 같게 유지한다.
        // - 실패 원인(이메일 없음 / 비밀번호 불일치 / 소셜 전용 / 비활성 / 잠금 / 삭제예약)과 무관하게
        //   외부에는 동일한 메시지로 응답해 계정 상태를 추론할 수 없도록 한다.
        String normalizedEmail = normalizeEmail(email);
        loginAttemptService.enforceBeforeAuthentication(normalizedEmail, captchaToken, request);
        String rawPassword = password == null ? "" : password;
        if (isMissingLoginEmailCached(normalizedEmail)) {
            passwordEncoder.matches(rawPassword, dummyPasswordHash);
            performComplementaryPasswordChecks(rawPassword, null);
            loginAttemptService.recordFailedAttempt(normalizedEmail, null, request);
            throw new InvalidCredentialsException();
        }

        long missingLoginCacheGeneration = missingLoginEmailCache.generation();
        Optional<UserRepository.LoginPasswordProjection> loginPassword =
                userRepository.findLoginPasswordByEmail(normalizedEmail);
        if (loginPassword.isEmpty()) {
            cacheMissingLoginEmail(normalizedEmail, missingLoginCacheGeneration);
            passwordEncoder.matches(rawPassword, dummyPasswordHash);
            performComplementaryPasswordChecks(rawPassword, null);
            loginAttemptService.recordFailedAttempt(normalizedEmail, null, request);
            throw new InvalidCredentialsException();
        }

        UserEntity user = userRepository.findByEmail(normalizedEmail).orElse(null);
        String storedHash = user != null
                ? user.getPassword()
                : loginPassword.map(UserRepository.LoginPasswordProjection::getPassword).orElse(null);
        boolean malformedBcryptHash = isMalformedBcryptHash(storedHash);
        String hashToCompare = storedHash != null && !malformedBcryptHash ? storedHash : dummyPasswordHash;
        boolean passwordOk = passwordEncoder.matches(rawPassword, hashToCompare);

        if (user == null || storedHash == null || malformedBcryptHash || !passwordOk || !isLoginAuthorValid(user)) {
            performComplementaryPasswordChecks(rawPassword, malformedBcryptHash ? null : storedHash);
            loginAttemptService.recordFailedAttempt(normalizedEmail, user, request);
            throw new InvalidCredentialsException();
        }

        if (emailVerificationRequired && !user.isEmailVerified()) {
            // 비밀번호가 맞은 경우에만 미인증 상태를 알려준다(비밀번호를 모르는 쪽에는 계정 상태가 드러나지 않음).
            // 실패 횟수로 세지 않아 인증 대기 중인 사용자가 잠기지 않게 한다.
            throw new com.example.common.exception.EmailNotVerifiedException(normalizedEmail);
        }

        clearExpiredLockIfNecessary(user);
        upgradePasswordHashIfNecessary(user, rawPassword, storedHash);
        loginAttemptService.recordSuccessfulLogin(normalizedEmail, request);

        // 일일 출석 보너스 체크
        int currentCheerPoints = checkAndApplyDailyLoginBonus(Objects.requireNonNull(user));

        int tokenVersion = Optional.ofNullable(user.getTokenVersion()).orElse(0);
        String accessToken = jwtUtil.createJwt(
                user.getEmail(),
                user.getRole(),
                user.getId(),
                jwtUtil.getAccessTokenExpirationTime(),
                tokenVersion);

        // Refresh Token 생성
        String refreshToken = authSessionService.issueRefreshToken(
                user.getEmail(),
                user.getRole(),
                user.getId(),
                tokenVersion,
                request);
        accountSecurityService.handleSuccessfulLoginAsync(user, request);

        Map<String, Object> profileData = new HashMap<>();
        profileData.put("id", user.getId());
        profileData.put("name", user.getName());
        profileData.put("role", user.getRole());
        profileData.put("handle", user.getHandle());
        profileData.put("cheerPoints", currentCheerPoints);

        return new LoginResult(
                accessToken,
                refreshToken,
                profileData);
    }

    private void performComplementaryPasswordChecks(String rawPassword, String storedHash) {
        Integer storedBcryptStrength = bcryptStrength(storedHash);
        for (Map.Entry<Integer, String> dummyHash : dummyBcryptPasswordHashes.entrySet()) {
            if (!dummyHash.getKey().equals(storedBcryptStrength)) {
                passwordEncoder.matches(rawPassword, dummyHash.getValue());
            }
        }
        if (storedBcryptStrength != null) {
            passwordEncoder.matches(rawPassword, dummyPasswordHash);
        }
    }

    private Integer bcryptStrength(String storedHash) {
        if (storedHash == null || !storedHash.startsWith("{bcrypt}")) {
            return null;
        }
        java.util.regex.Matcher matcher = BCRYPT_HASH_PATTERN.matcher(
                storedHash.substring("{bcrypt}".length()));
        if (!matcher.matches()) {
            return null;
        }
        try {
            int strength = Integer.parseInt(matcher.group(1));
            return strength >= 4 && strength <= 31 ? strength : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private boolean isMalformedBcryptHash(String storedHash) {
        return storedHash != null
                && storedHash.startsWith("{bcrypt}")
                && bcryptStrength(storedHash) == null;
    }

    private boolean isMissingLoginEmailCached(String normalizedEmail) {
        if (normalizedEmail == null || normalizedEmail.isBlank()) {
            return false;
        }
        return missingLoginEmailCache.contains(normalizedEmail);
    }

    private void cacheMissingLoginEmail(String normalizedEmail, long expectedGeneration) {
        if (normalizedEmail == null || normalizedEmail.isBlank()) {
            return;
        }
        missingLoginEmailCache.recordIfGenerationUnchanged(normalizedEmail, expectedGeneration);
    }

    private void evictMissingLoginEmail(String normalizedEmail) {
        if (normalizedEmail == null || normalizedEmail.isBlank()) {
            return;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    missingLoginEmailCache.evict(normalizedEmail);
                }
            });
            return;
        }
        missingLoginEmailCache.evict(normalizedEmail);
    }

    /**
     * 일일 출석 보너스 지급 (5포인트)
     * 마지막 로그인 날짜(lastLoginDate)를 확인하여 오늘 첫 로그인인 경우 지급
     */
    @Transactional
    public int checkAndApplyDailyLoginBonus(@NonNull UserEntity user) {
        LocalDate today = LocalDate.now(DAILY_BONUS_ZONE);

        boolean shouldAward = Optional.ofNullable(user.getLastBonusDate())
                .map(lastBonusDate -> lastBonusDate.isBefore(today))
                .orElse(true);

        int currentCheerPoints = Optional.ofNullable(user.getCheerPoints()).orElse(0);
        LocalDateTime now = LocalDateTime.now();
        if (shouldAward) {
            currentCheerPoints += DAILY_LOGIN_BONUS_POINTS;
            user.setCheerPoints(currentCheerPoints);
            user.setLastBonusDate(today);
            log.info("Daily Login Bonus (5 points) awarded to userId: {}. Current Points: {}", user.getId(),
                    currentCheerPoints);
        } else if (user.getCheerPoints() == null) {
            user.setCheerPoints(currentCheerPoints);
        }

        user.setLastLoginDate(now);
        userRepository.save(user);

        return currentCheerPoints;
    }

    @Transactional
    public void deleteRefreshTokenByEmail(String email) {
        authSessionService.deleteRefreshTokenByEmail(email);
    }

    /**
     * 프로필 업데이트
     */
    @Transactional
    public UserEntity updateProfile(@NonNull Long id, @NonNull UserProfileDto updateDto) {
        return userProfileService.updateProfile(id, updateDto);
    }

    /**
     * 비밀번호 변경 (소셜 로그인 사용자도 비밀번호 설정 가능)
     */
    @Transactional
    public void changePassword(Long userId, String currentPassword, String newPassword) {
        UserEntity user = findUserById(Objects.requireNonNull(userId));

        // 현재 비밀번호가 설정되어 있는 경우에만 검증
        if (user.getPassword() != null) {
            if (currentPassword == null || currentPassword.isEmpty()) {
                throw new BadRequestBusinessException("CURRENT_PASSWORD_REQUIRED", "현재 비밀번호를 입력해주세요.");
            }
            if (!passwordEncoder.matches(currentPassword, user.getPassword())) {
                throw new InvalidCredentialsException("현재 비밀번호가 일치하지 않습니다.");
            }
        }

        // 새 비밀번호 암호화 및 저장 (DelegatingPasswordEncoder가 {argon2} prefix 포함해서 인코딩)
        user.setPassword(passwordEncoder.encode(newPassword));
        user.setTokenVersion(Optional.ofNullable(user.getTokenVersion()).orElse(0) + 1);
        userRepository.save(user);
        evictMissingLoginEmail(normalizeEmail(user.getEmail()));
        refreshRepository.deleteByEmail(user.getEmail());
        accountSecurityService.recordPasswordChanged(userId);

        log.info("Password changed/set for user ID: {}", userId);
    }

    /**
     * 계정 삭제 (회원탈퇴)
     */
    @Transactional
    public LocalDateTime deleteAccount(Long userId, String password) {
        return accountDeletionService.scheduleAccountDeletion(userId, password);
    }

    /**
     * 연동된 소셜 계정 목록 조회
     */
    @Transactional(readOnly = true)
    public java.util.List<com.example.mypage.dto.UserProviderDto> getConnectedProviders(Long userId) {
        return userProfileService.getConnectedProviders(userId);
    }

    /**
     * 소셜 계정 연동 해제
     */
    @Transactional
    public void unlinkProvider(Long userId, String provider) {
        userProfileService.unlinkProvider(userId, provider);
    }

    /**
     * 사용자가 카카오 또는 네이버로 연동되어 있는지 확인 (메이트 인증용)
     */
    @Transactional(readOnly = true)
    public boolean isSocialVerified(Long userId) {
        return userProfileService.isSocialVerified(userId);
    }

    /**
     * ID로 사용자 조회
     */
    @Transactional(readOnly = true)
    public UserEntity findUserById(@NonNull Long id) {
        return userRepository.findById(id)
                .orElseThrow(() -> new UserNotFoundException(id));
    }

    @Transactional(readOnly = true)
    public Map<Long, String> findUserHandlesByIds(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Map.of();
        }

        Set<Long> distinctIds = new LinkedHashSet<>();
        for (Long userId : userIds) {
            if (userId != null) {
                distinctIds.add(userId);
            }
        }
        if (distinctIds.isEmpty()) {
            return Map.of();
        }

        List<Long> orderedIds = new ArrayList<>(distinctIds);
        Map<Long, String> handlesById = new HashMap<>();
        for (int offset = 0; offset < orderedIds.size(); offset += USER_HANDLE_LOOKUP_BATCH_SIZE) {
            List<Long> batch = orderedIds.subList(
                    offset,
                    Math.min(offset + USER_HANDLE_LOOKUP_BATCH_SIZE, orderedIds.size()));
            for (UserEntity user : userRepository.findAllById(batch)) {
                handlesById.put(user.getId(), user.getHandle());
            }
        }

        for (Long userId : distinctIds) {
            if (!handlesById.containsKey(userId)) {
                throw new UserNotFoundException(userId);
            }
        }

        return Collections.unmodifiableMap(handlesById);
    }

    @Transactional
    public UserEntity findUserByIdForUpdate(@NonNull Long id) {
        return userRepository.findByIdForWrite(id)
                .orElseThrow(() -> new UserNotFoundException(id));
    }

    /**
     * 이메일 중복 체크
     */
    @Transactional(readOnly = true)
    public boolean isEmailExists(String email) {
        return userRepository.existsByEmail(normalizeEmail(email));
    }

    /**
     * 이메일로 사용자 ID 조회
     */
    @Transactional(readOnly = true)
    public Long getUserIdByEmail(String email) {
        String input = Optional.ofNullable(email).map(String::trim).orElse("");
        if (input.isBlank()) {
            throw new UserNotFoundException("email", email);
        }

        // 1. Try finding by email
        Optional<UserEntity> userByEmail = userRepository.findByEmail(normalizeEmail(input));
        if (userByEmail.isPresent()) {
            return userByEmail.get().getId();
        }

        // 2. Try parsing as Long (userId) for migration compatibility
        return tryParseLong(input)
                .flatMap(userRepository::findById)
                .map(UserEntity::getId)
                .orElseThrow(() -> new UserNotFoundException("email/id", email));
    }

    private Optional<Long> tryParseLong(String value) {
        try {
            return Optional.of(Long.valueOf(value));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /**
     * 이메일로 사용자 DTO 조회
     */
    @Transactional(readOnly = true)
    public UserDto findUserByEmail(String email) {
        String normalizedEmail = normalizeEmail(email);
        return userRepository.findByEmail(normalizedEmail)
                .map(this::convertToUserDto)
                .orElseThrow(() -> new UserNotFoundException("email", email));
    }

    /**
     * 공개 프로필 조회 (핸들 기준)
     */
    @Transactional(readOnly = true)
    public com.example.auth.dto.PublicUserProfileDto getPublicUserProfileByHandle(String handle, Long currentUserId) {
        return userProfileService.getPublicUserProfileByHandle(handle, currentUserId);
    }

    @Transactional(readOnly = true)
    public Long getUserIdByHandle(String handle) {
        return userProfileService.getUserIdByHandle(handle);
    }

    /**
     * 비밀번호 검증
     * [Security Fix - Critical #2] 로그인 성공 시 레거시 BCrypt 해시를 Argon2id로 자동 재인코딩한다.
     * DelegatingPasswordEncoder는 prefix({bcrypt}/{argon2})로 알고리즘을 구분하므로
     * 기존 {bcrypt} 해시는 그대로 검증 가능하며 성공 시 조용히 업그레이드한다.
     */
    private void upgradePasswordHashIfNecessary(UserEntity user, String password, String storedHash) {
        // Upgrade-on-read: 기본 인코더(argon2)가 아니면 성공 로그인 시 재인코딩
        try {
            if (storedHash != null && !storedHash.startsWith("{argon2}")) {
                user.setPassword(passwordEncoder.encode(password));
                userRepository.save(user);
                log.info("Password hash upgraded to Argon2id for user ID: {}", user.getId());
            }
        } catch (RuntimeException e) {
            // 업그레이드 실패가 로그인 자체를 막아선 안 된다.
            log.warn("Failed to upgrade password hash for user ID: {}: {}", user.getId(), e.getMessage());
        }
    }

    /**
     * 로그인 전 계정 상태 검증
     * - 비활성 계정(enabled=false) 차단
     * - 잠금 계정(locked=true) 차단, 단 잠금 만료 시 허용
     */
    private boolean isLoginAuthorValid(UserEntity user) {
        if (user.isPendingDeletion()) {
            return false;
        }

        if (!user.isEnabled()) {
            return false;
        }

        return AccountStatusUtil.isAccountUsable(user);
    }

    private void clearExpiredLockIfNecessary(UserEntity user) {
        if (user.isLocked() && user.getLockExpiresAt() != null && user.getLockExpiresAt().isBefore(LocalDateTime.now())) {
            user.setLocked(false);
            user.setLockExpiresAt(null);
            userRepository.save(user);
        }
    }

    private String normalizeEmail(String email) {
        return Optional.ofNullable(email)
                .map(value -> value.trim().toLowerCase(Locale.ROOT))
                .orElse("");
    }

    private UserDto convertToUserDto(UserEntity userEntity) {
        return UserDto.builder()
                .id(userEntity.getId())
                .handle(userEntity.getHandle())
                .name(userEntity.getName())
                .email(userEntity.getEmail())
                .favoriteTeam(userEntity.getFavoriteTeamId())
                .role(userEntity.getRole())
                .provider(userEntity.getProvider())
                .providerId(userEntity.getProviderId())
                .cheerPoints(userEntity.getCheerPoints())
                .build();
    }

    @Transactional(readOnly = true)
    public String ensureNameAvailable(Long userId, String name) {
        return userRegistrationService.ensureNameAvailable(userId, name);
    }
}
