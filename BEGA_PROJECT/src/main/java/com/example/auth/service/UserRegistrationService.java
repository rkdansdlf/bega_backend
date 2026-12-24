package com.example.auth.service;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.auth.dto.AvailabilityCheckResponseDto;
import com.example.auth.dto.SignupDto;
import com.example.auth.dto.UserDto;
import com.example.auth.entity.Role;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.auth.util.LogMaskingUtil;
import com.example.common.exception.AuthenticationRequiredException;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.DuplicateEmailException;
import com.example.common.exception.DuplicateHandleException;
import com.example.common.exception.DuplicateNameException;
import com.example.common.exception.InvalidCredentialsException;
import com.example.common.exception.TeamNotFoundException;
import com.example.common.exception.UserNotFoundException;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;

@Service
public class UserRegistrationService {

    private static final Logger log = LoggerFactory.getLogger(UserRegistrationService.class);
    private static final Pattern HANDLE_PATTERN = Pattern.compile("^@[a-z0-9_]{1,14}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private final UserRepository userRepository;
    private final TeamRepository teamRepository;
    private final PasswordEncoder passwordEncoder;

    public UserRegistrationService(
            UserRepository userRepository,
            TeamRepository teamRepository,
            PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.teamRepository = teamRepository;
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * 회원가입
     */
    @Transactional
    public UserEntity saveUser(@NonNull SignupDto signupDto, Consumer<String> onMissingLoginEmailEvict) {
        UserDto userDto = Objects.requireNonNull(signupDto.toUserDto());
        normalizeUserEmail(userDto);
        this.signUp(userDto, onMissingLoginEmailEvict);

        return findUserByEmailOrThrow(userDto.getEmail());
    }

    /**
     * 회원가입 메인 로직
     */
    @Transactional
    public void signUp(@NonNull UserDto userDto, Consumer<String> onMissingLoginEmailEvict) {
        normalizeUserEmail(userDto);
        // [Security Fix - High #2] 이메일 평문 로깅 방지 (CWE-532)
        log.info("--- [SignUp] Attempt - Email: {} ---", LogMaskingUtil.maskEmail(userDto.getEmail()));

        Optional<UserEntity> existingUser = userRepository.findByEmail(userDto.getEmail());

        if (existingUser.isPresent()) {
            handleExistingUser(existingUser.get());
            return;
        }

        createNewUser(userDto, onMissingLoginEmailEvict);
    }

    /**
     * 핸들 유효성 검증 및 정규화
     */
    public String validateAndNormalizeHandle(String handle) {
        if (handle == null || handle.trim().isEmpty()) {
            throw new IllegalArgumentException("아이디(@handle)는 필수 입력 항목입니다.");
        }

        String trimmedHandle = handle.trim();
        if (!trimmedHandle.startsWith("@")) {
            trimmedHandle = "@" + trimmedHandle;
        }
        trimmedHandle = trimmedHandle.toLowerCase(Locale.ROOT);

        // 정책: 시작은 @, 최대 15자, 영문/숫자/_ 만 허용
        if (trimmedHandle.length() > 15) {
            throw new IllegalArgumentException("아이디(@handle)는 최대 15자까지 가능합니다.");
        }

        if (!HANDLE_PATTERN.matcher(trimmedHandle).matches()) {
            throw new IllegalArgumentException("아이디(@handle)는 영문, 숫자, 밑줄(_)만 포함할 수 있습니다.");
        }

        return trimmedHandle;
    }

    @Transactional(readOnly = true)
    public AvailabilityCheckResponseDto checkHandleAvailability(String handle) {
        String normalizedHandle = validateAndNormalizeHandle(handle);
        return new AvailabilityCheckResponseDto(
                !userRepository.existsByHandle(normalizedHandle),
                normalizedHandle);
    }

    @Transactional(readOnly = true)
    public AvailabilityCheckResponseDto checkEmailAvailability(String email) {
        String normalizedEmail = validateAndNormalizeEmail(email);
        return new AvailabilityCheckResponseDto(
                !userRepository.existsByEmail(normalizedEmail),
                normalizedEmail);
    }

    public String validateAndNormalizeEmail(String email) {
        String normalizedEmail = normalizeEmail(email);
        if (normalizedEmail.isBlank()) {
            throw new BadRequestBusinessException("EMAIL_REQUIRED", "이메일을 입력해 주세요.");
        }
        if (!EMAIL_PATTERN.matcher(normalizedEmail).matches()) {
            throw new BadRequestBusinessException("EMAIL_INVALID", "유효하지 않은 이메일 형식입니다.");
        }
        return normalizedEmail;
    }

    @Transactional(readOnly = true)
    public String ensureNameAvailable(Long userId, String name) {
        if (userId == null) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }

        String normalizedName = name == null ? "" : name.trim();
        if (normalizedName.isBlank()) {
            throw new BadRequestBusinessException("NAME_REQUIRED", "닉네임을 입력해 주세요.");
        }
        if (normalizedName.length() < 2) {
            throw new BadRequestBusinessException("NAME_TOO_SHORT", "닉네임은 최소 2자 이상이어야 합니다.");
        }
        if (normalizedName.length() > 20) {
            throw new BadRequestBusinessException("NAME_TOO_LONG", "닉네임은 20자 이하여야 합니다.");
        }

        UserEntity target = userRepository.findById(userId).orElseThrow(() -> new UserNotFoundException(userId));
        Optional<UserEntity> existing = userRepository.findByNameIgnoreCase(normalizedName);
        if (existing.isPresent() && !existing.get().getId().equals(target.getId())) {
            throw new DuplicateNameException(normalizedName);
        }

        return normalizedName;
    }

    private void normalizeUserEmail(UserDto userDto) {
        if (userDto != null && userDto.getEmail() != null) {
            userDto.setEmail(normalizeEmail(userDto.getEmail()));
        }
    }

    /**
     * 기존 사용자 처리.
     * 일반 회원가입은 이미 등록된 이메일이면 항상 409(중복)로 거절한다.
     * 소셜 계정 연동은 인증된 사용자 + OAuth2 검증을 거치는 전용 절차에서만 허용하며,
     * 비로그인 회원가입 요청으로는 기존 계정의 provider 정보를 절대 변경하지 않는다.
     */
    private void handleExistingUser(UserEntity existingUser) {
        log.warn("Attempted signup with existing account: userId={}", existingUser.getId());
        throw new DuplicateEmailException(existingUser.getEmail());
    }

    /**
     * 신규 사용자 생성
     */
    private void createNewUser(@NonNull UserDto userDto, Consumer<String> onMissingLoginEmailEvict) {
        String handle = validateAndNormalizeHandle(userDto.getHandle());
        if (userRepository.existsByHandle(handle)) {
            throw new DuplicateHandleException(handle);
        }

        String favoriteTeamName = userDto.getFavoriteTeam();
        String roleKey = getRoleKeyByFavoriteTeam(favoriteTeamName);
        String teamId = getTeamIdByFavoriteTeamName(favoriteTeamName);
        TeamEntity team = findTeamById(teamId);
        String encodedPassword = encodePasswordIfPresent(userDto.getPassword());

        UserEntity user = UserEntity.builder()
                .name(userDto.getName())
                .handle(handle)
                .uniqueId(UUID.randomUUID())
                .email(userDto.getEmail())
                .password(encodedPassword)
                .favoriteTeam(team)
                .role(roleKey)
                // /signup 의 provider/providerId 는 클라이언트 입력이므로 신뢰하지 않는다:
                // 항상 LOCAL 계정으로 만들고 미인증으로 시작한다(소셜 연결은 OAuth 흐름에서만).
                .provider("LOCAL")
                .providerId(null)
                .emailVerified(false)
                .build();

        try {
            userRepository.save(Objects.requireNonNull(user));
            if (onMissingLoginEmailEvict != null) {
                onMissingLoginEmailEvict.accept(user.getEmail());
            }
        } catch (DataIntegrityViolationException ex) {
            RuntimeException mapped = mapDuplicateUserConstraint(ex, user.getEmail(), handle);
            if (mapped != null) {
                throw mapped;
            }
            throw ex;
        }
    }

    private UserEntity findUserByEmailOrThrow(String email) {
        return userRepository.findByEmail(normalizeEmail(email))
                .orElseThrow(() -> new InvalidCredentialsException());
    }

    private String normalizeEmail(String email) {
        return Optional.ofNullable(email)
                .map(value -> value.trim().toLowerCase(Locale.ROOT))
                .orElse("");
    }

    private RuntimeException mapDuplicateUserConstraint(
            DataIntegrityViolationException exception,
            String email,
            String handle) {
        String message = exception.getMostSpecificCause() != null
                ? exception.getMostSpecificCause().getMessage()
                : exception.getMessage();
        if (message == null) {
            return null;
        }

        String loweredMessage = message.toLowerCase(Locale.ROOT);
        if (loweredMessage.contains("uq_users_handle")
                || loweredMessage.contains(" users(handle)")
                || loweredMessage.contains(" users (handle)")
                || loweredMessage.contains(".handle")) {
            return new DuplicateHandleException(handle);
        }

        if (loweredMessage.contains("uq_users_email")
                || loweredMessage.contains(" users(email)")
                || loweredMessage.contains(" users (email)")
                || loweredMessage.contains(".email")) {
            return new DuplicateEmailException(email);
        }

        return null;
    }

    /**
     * 팀 ID로 팀 조회
     */
    private TeamEntity findTeamById(String teamId) {
        if (teamId == null) {
            return null;
        }

        log.info("Fetching TeamEntity with ID: {}", teamId);
        return teamRepository.findById(teamId)
                .orElseThrow(() -> new TeamNotFoundException(teamId));
    }

    private String encodePasswordIfPresent(String password) {
        return password != null ? passwordEncoder.encode(password) : null;
    }

    /**
     * 일반 회원가입 시 항상 USER 역할 부여 (팀과 무관)
     */
    private String getRoleKeyByFavoriteTeam(String teamName) {
        // 모든 일반 가입자는 ROLE_USER
        return Role.USER.getKey();
    }

    private String getTeamIdByFavoriteTeamName(String teamName) {
        if (teamName == null || "없음".equals(teamName) || teamName.trim().isEmpty()) {
            return null;
        }

        return switch (teamName) {
            case "삼성 라이온즈" -> "SS";
            case "롯데 자이언츠" -> "LT";
            case "LG 트윈스" -> "LG";
            case "두산 베어스" -> "DB";
            case "키움 히어로즈" -> "KH";
            case "한화 이글스" -> "HH";
            case "SSG 랜더스" -> "SSG";
            case "NC 다이노스" -> "NC";
            case "KT 위즈" -> "KT";
            case "기아 타이거즈", "KIA 타이거즈" -> "KIA";
            default -> null;
        };
    }
}
