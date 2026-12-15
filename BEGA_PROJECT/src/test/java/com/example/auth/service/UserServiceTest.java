package com.example.auth.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.mockito.ArgumentCaptor;
import com.example.auth.entity.UserEntity;
import com.example.auth.entity.UserProvider;
import com.example.auth.dto.PublicUserProfileDto;
import com.example.auth.dto.UserDto;
import com.example.auth.util.JWTUtil;
import com.example.common.exception.DuplicateEmailException;
import com.example.common.exception.InvalidCredentialsException;
import com.example.auth.repository.UserProviderRepository;
import com.example.auth.repository.UserRepository;
import com.example.auth.repository.UserBlockRepository;
import com.example.auth.repository.UserFollowRepository;
import com.example.auth.repository.RefreshRepository;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.DuplicateHandleException;
import com.example.common.exception.DuplicateNameException;
import com.example.common.exception.UserNotFoundException;
import com.example.mypage.dto.UserProfileDto;
import com.example.mypage.dto.UserProviderDto;
import com.example.common.web.ClientIpResolver;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import com.example.media.service.MediaLinkService;
import com.example.mate.service.PartyService;
import com.example.profile.storage.service.ProfileImageService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @InjectMocks
    private UserService userService;

    @Mock
    private UserRepository userRepository;

    @Mock
    private TeamRepository teamRepository;

    @Mock
    private RefreshRepository refreshRepository;

    @Mock
    private UserFollowRepository userFollowRepository;

    @Mock
    private UserBlockRepository userBlockRepository;

    @Mock
    private UserProviderRepository userProviderRepository;

    @Mock
    private PasswordEncoder bCryptPasswordEncoder;

    @Mock
    private com.example.auth.util.JWTUtil jwtUtil;

    @Mock
    private PartyService partyService;

    @Mock
    private ProfileImageService profileImageService;

    @Mock
    private ClientIpResolver clientIpResolver;

    @Mock
    private AccountDeletionService accountDeletionService;

    @Mock
    private AccountSecurityService accountSecurityService;

    @Mock
    private AuthSessionService authSessionService;

    @Mock
    private LoginAttemptService loginAttemptService;

    @Mock
    private MediaLinkService mediaLinkService;

    @BeforeEach
    void clearConstructorInteractions() {
        clearInvocations(bCryptPasswordEncoder);
    }

    @Test
    void updateProfile_withNullProfileImageUrl_keepsExistingUrl() {
        UserEntity user = baseUser("https://cdn.example.com/old.png");
        when(userRepository.findByIdForWrite(1L)).thenReturn(Optional.of(user));
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        UserProfileDto updateDto = UserProfileDto.builder()
                .name("newName")
                .email("user@example.com")
                .favoriteTeam(null)
                .bio("hi")
                .profileImageUrl(null)
                .build();

        UserEntity result = userService.updateProfile(1L, updateDto);

        assertEquals("https://cdn.example.com/old.png", result.getProfileImageUrl());
        assertEquals("newName", result.getName());
        verify(userRepository).save(user);
    }

    @Test
    void updateProfile_withBlankProfileImageUrl_keepsExistingUrl() {
        UserEntity user = baseUser("https://cdn.example.com/old.png");
        when(userRepository.findByIdForWrite(1L)).thenReturn(Optional.of(user));
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        UserProfileDto updateDto = UserProfileDto.builder()
                .name("newName")
                .email("user@example.com")
                .favoriteTeam(null)
                .bio("hi")
                .profileImageUrl("")
                .build();

        UserEntity result = userService.updateProfile(1L, updateDto);

        assertEquals("https://cdn.example.com/old.png", result.getProfileImageUrl());
        assertEquals("newName", result.getName());
        verify(userRepository).save(user);
    }

    @Test
    void updateProfile_withNewProfileImageUrl_updatesUrl() {
        UserEntity user = baseUser("https://cdn.example.com/old.png");
        when(userRepository.findByIdForWrite(1L)).thenReturn(Optional.of(user));
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(profileImageService.normalizeProfileStoragePath("https://cdn.example.com/old.png"))
                .thenReturn("https://cdn.example.com/old.png");
        when(profileImageService.normalizeProfileStoragePath("https://cdn.example.com/new.png"))
                .thenReturn("https://cdn.example.com/new.png");
        when(profileImageService.getProfileImageUrlForUser(1L, "https://cdn.example.com/old.png"))
                .thenReturn("https://cdn.example.com/old.png");
        when(profileImageService.normalizeProfileStoragePathForUser(1L, "https://cdn.example.com/new.png"))
                .thenReturn("profiles/1/new.webp");
        when(mediaLinkService.syncProfileLinks(1L, "profiles/1/new.webp"))
                .thenReturn(new MediaLinkService.ProfileLinkResult("profiles/1/new.webp", null));

        UserProfileDto updateDto = UserProfileDto.builder()
                .name("newName")
                .email("user@example.com")
                .favoriteTeam(null)
                .bio("hi")
                .profileImageUrl("https://cdn.example.com/new.png")
                .build();

        UserEntity result = userService.updateProfile(1L, updateDto);

        assertEquals("profiles/1/new.webp", result.getProfileImageUrl());
        assertEquals("newName", result.getName());
        verify(userRepository).save(user);
    }

    @Test
    void updateProfileWithEquivalentManagedPathSynchronizesPrimaryAndFeedLinks() {
        String key = "media/profile/1/current.webp";
        String feed = "media/profile-feed/1/current.webp";
        String previousUrl = "https://cdn.example.invalid/media/profile/1/current.webp?signature=synthetic";
        UserEntity user = baseUser(previousUrl);
        when(userRepository.findByIdForWrite(1L)).thenReturn(Optional.of(user));
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(profileImageService.normalizeProfileStoragePath(previousUrl)).thenReturn(key);
        when(profileImageService.normalizeProfileStoragePath(key)).thenReturn(key);
        when(mediaLinkService.syncProfileLinks(1L, key)).thenReturn(new MediaLinkService.ProfileLinkResult(key, feed));

        var result = userService.updateProfile(1L, UserProfileDto.builder().name("newName")
                .email("user@example.com").profileImageUrl(key).build());

        assertEquals(key, result.getProfileImageUrl());
        assertEquals(feed, result.getProfileFeedImageUrl());
        verify(mediaLinkService).syncProfileLinks(1L, key);
    }

    @Test
    void getPublicUserProfileByHandle_resolvesProfileImageUrl() {
        UserEntity user = baseUser("https://cdn.example.com/old.png");
        when(userRepository.findByHandle("@user")).thenReturn(Optional.of(user));
        when(profileImageService.getProfileImageUrlForUser(1L, "https://cdn.example.com/old.png"))
                .thenReturn("https://cdn.example.com/old.png?v=resolved");

        PublicUserProfileDto result = userService.getPublicUserProfileByHandle("@user", null);

        assertEquals("@user", result.getHandle());
        assertEquals("https://cdn.example.com/old.png?v=resolved", result.getProfileImageUrl());
        verify(profileImageService).getProfileImageUrlForUser(1L, "https://cdn.example.com/old.png");
    }

    @Test
    void getPublicUserProfileByHandle_normalizesMixedCaseHandleToLowercase() {
        UserEntity user = baseUser("https://cdn.example.com/old.png");
        when(userRepository.findByHandle("@user")).thenReturn(Optional.of(user));
        when(profileImageService.getProfileImageUrlForUser(1L, "https://cdn.example.com/old.png"))
                .thenReturn("https://cdn.example.com/old.png?v=resolved");

        PublicUserProfileDto result = userService.getPublicUserProfileByHandle("@User", null);

        assertEquals("@user", result.getHandle());
        verify(userRepository).findByHandle("@user");
    }

    @Test
    void getPublicUserProfileByHandle_decodesPercentEncodedHandle() {
        UserEntity user = baseUser("https://cdn.example.com/old.png");
        when(userRepository.findByHandle("@user")).thenReturn(Optional.of(user));
        when(profileImageService.getProfileImageUrlForUser(1L, "https://cdn.example.com/old.png"))
                .thenReturn("https://cdn.example.com/old.png?v=resolved");

        PublicUserProfileDto result = userService.getPublicUserProfileByHandle("%40User", null);

        assertEquals("@user", result.getHandle());
        verify(userRepository).findByHandle("@user");
    }

    @Test
    void getPublicUserProfileByHandle_fallsBackToLegacyHandleWithoutPrefix() {
        UserEntity user = baseUser("https://cdn.example.com/old.png");
        user.setHandle("user");
        when(userRepository.findByHandle("@user")).thenReturn(Optional.empty());
        when(userRepository.findByHandle("user")).thenReturn(Optional.of(user));
        when(profileImageService.getProfileImageUrlForUser(1L, "https://cdn.example.com/old.png"))
                .thenReturn("https://cdn.example.com/old.png?v=resolved");

        PublicUserProfileDto result = userService.getPublicUserProfileByHandle("%40User", null);

        assertEquals("user", result.getHandle());
        verify(userRepository).findByHandle("@user");
        verify(userRepository).findByHandle("user");
    }

    @Test
    void getPublicUserProfileByHandle_withMissingProfileImage_returnsNullWithoutResolver() {
        UserEntity user = baseUser(null);
        when(userRepository.findByHandle("@user")).thenReturn(Optional.of(user));

        PublicUserProfileDto result = userService.getPublicUserProfileByHandle("@user", null);

        assertEquals(null, result.getProfileImageUrl());
        verify(profileImageService, never()).getProfileImageUrlForUser(any(), any());
    }

    @Test
    void getPublicUserProfileByHandle_privateAccountRequiresFollower() {
        UserEntity user = baseUser("https://cdn.example.com/private.png");
        user.setPrivateAccount(true);
        when(userRepository.findByHandle("@user")).thenReturn(Optional.of(user));

        assertThrows(AccessDeniedException.class, () -> userService.getPublicUserProfileByHandle("@user", null));
    }

    @Test
    void getPublicUserProfileByHandle_privateAccountAllowsFollower() {
        UserEntity user = baseUser("https://cdn.example.com/private.png");
        user.setPrivateAccount(true);
        when(userRepository.findByHandle("@user")).thenReturn(Optional.of(user));
        when(userFollowRepository.existsById(any())).thenReturn(true);

        PublicUserProfileDto result = userService.getPublicUserProfileByHandle("@user", 99L);

        assertEquals("@user", result.getHandle());
        verify(userFollowRepository).existsById(any());
    }

    @Test
    void changePassword_invalidatesExistingSessions() {
        UserEntity user = baseUser("https://cdn.example.com/old.png");
        user.setPassword("encoded-old-password");
        user.setTokenVersion(2);
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("current-password", "encoded-old-password")).thenReturn(true);
        when(bCryptPasswordEncoder.encode("new-password")).thenReturn("encoded-new-password");

        userService.changePassword(1L, "current-password", "new-password");

        assertEquals("encoded-new-password", user.getPassword());
        assertEquals(3, user.getTokenVersion());
        verify(userRepository).save(user);
        verify(refreshRepository).deleteByEmail("user@example.com");
    }

    @Test
    void changePassword_setsPasswordForPasswordlessSocialAccount() {
        UserEntity user = baseUser(null);
        user.setProvider("GOOGLE");
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.encode("new-password")).thenReturn("encoded-new-password");

        userService.changePassword(1L, null, "new-password");

        assertEquals("encoded-new-password", user.getPassword());
        assertEquals(1, user.getTokenVersion());
        verify(bCryptPasswordEncoder, never()).matches(any(), any());
        verify(userRepository).save(user);
        verify(refreshRepository).deleteByEmail("user@example.com");
    }

    @Test
    void changePassword_evictsPreviouslyCachedMissingLoginEmailForSocialAccount() {
        when(userRepository.findLoginPasswordByEmail("user@example.com")).thenReturn(Optional.empty());

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "new-password"));

        UserEntity socialUser = baseUser(null);
        socialUser.setProvider("GOOGLE");
        when(userRepository.findById(1L)).thenReturn(Optional.of(socialUser));
        when(bCryptPasswordEncoder.encode("new-password")).thenReturn("encoded-new-password");

        userService.changePassword(1L, null, "new-password");

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "new-password"));

        verify(userRepository, times(2)).findLoginPasswordByEmail("user@example.com");
    }

    @Test
    void checkAndApplyDailyLoginBonus_awardsPointsOnlyOncePerDay() {
        UserEntity user = baseUser(null);
        user.setCheerPoints(10);

        int firstLoginPoints = userService.checkAndApplyDailyLoginBonus(user);
        int secondLoginPoints = userService.checkAndApplyDailyLoginBonus(user);

        assertEquals(15, firstLoginPoints);
        assertEquals(15, secondLoginPoints);
        assertEquals(LocalDate.now(UserService.DAILY_BONUS_ZONE), user.getLastBonusDate());
        verify(userRepository, times(2)).save(user);
    }

    @Test
    void checkAndApplyDailyLoginBonus_preservesExistingPointsWhenAlreadyAwardedToday() {
        UserEntity user = baseUser(null);
        user.setCheerPoints(7);
        user.setLastBonusDate(LocalDate.now(UserService.DAILY_BONUS_ZONE));

        int currentPoints = userService.checkAndApplyDailyLoginBonus(user);

        assertEquals(7, currentPoints);
        assertEquals(LocalDate.now(UserService.DAILY_BONUS_ZONE), user.getLastBonusDate());
        verify(userRepository).save(user);
    }

    // --- deleteAccount ---

    @Test
    void deleteAccount_delegatesToAccountDeletionService() {
        LocalDateTime expectedTime = LocalDateTime.of(2026, 4, 15, 12, 0);
        when(accountDeletionService.scheduleAccountDeletion(1L, "password123"))
                .thenReturn(expectedTime);

        LocalDateTime result = userService.deleteAccount(1L, "password123");

        assertEquals(expectedTime, result);
        verify(accountDeletionService).scheduleAccountDeletion(1L, "password123");
    }

    // --- unlinkProvider ---

    @Test
    void unlinkProvider_removesProviderWhenPasswordExists() {
        UserEntity user = baseUser(null);
        user.setPassword("encoded-password");
        when(userRepository.findByIdForWrite(1L)).thenReturn(Optional.of(user));

        userService.unlinkProvider(1L, "google");

        verify(userProviderRepository).deleteByUserIdAndProvider(1L, "google");
        verify(accountSecurityService).recordProviderUnlinked(1L, "google");
    }

    @Test
    void unlinkProvider_throwsWhenLastProviderAndNoPassword() {
        UserEntity user = baseUser(null);
        user.setPassword(null);
        when(userRepository.findByIdForWrite(1L)).thenReturn(Optional.of(user));
        when(userProviderRepository.findByUserId(1L))
                .thenReturn(List.of(buildProvider(user, "kakao")));

        assertThrows(BadRequestBusinessException.class,
                () -> userService.unlinkProvider(1L, "kakao"));
        verify(userProviderRepository, never()).deleteByUserIdAndProvider(any(), any());
    }

    // --- ensureNameAvailable ---

    @Test
    void ensureNameAvailable_throwsWhenNameTakenByOtherUser() {
        UserEntity currentUser = baseUser(null);
        UserEntity otherUser = UserEntity.builder().id(99L).name("TakenName").build();
        when(userRepository.findById(1L)).thenReturn(Optional.of(currentUser));
        when(userRepository.findByNameIgnoreCase("TakenName")).thenReturn(Optional.of(otherUser));

        assertThrows(DuplicateNameException.class,
                () -> userService.ensureNameAvailable(1L, "TakenName"));
    }

    @Test
    void ensureNameAvailable_succeedsWhenOwnNameOrAvailable() {
        UserEntity user = baseUser(null);
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));
        when(userRepository.findByNameIgnoreCase("originalName")).thenReturn(Optional.of(user));

        String result = userService.ensureNameAvailable(1L, "originalName");
        assertEquals("originalName", result);
    }

    @Test
    void validateAndNormalizeHandle_lowercasesCanonicalForm() {
        String result = userService.validateAndNormalizeHandle(" Slugger_01 ");

        assertEquals("@slugger_01", result);
    }

    @Test
    void checkHandleAvailability_returnsNormalizedHandle() {
        when(userRepository.existsByHandle("@slugger")).thenReturn(true);

        var result = userService.checkHandleAvailability(" @Slugger ");

        assertFalse(result.available());
        assertEquals("@slugger", result.normalized());
    }

    @Test
    void checkEmailAvailability_returnsNormalizedEmail() {
        when(userRepository.existsByEmail("slugger@example.com")).thenReturn(false);

        var result = userService.checkEmailAvailability(" Slugger@Example.com ");

        assertTrue(result.available());
        assertEquals("slugger@example.com", result.normalized());
    }

    @Test
    void createNewUser_throwsDuplicateHandleExceptionForCanonicalHandle() {
        when(userRepository.findByEmail("slugger@example.com")).thenReturn(Optional.empty());
        when(userRepository.existsByHandle("@slugger")).thenReturn(true);

        var signupDto = com.example.auth.dto.SignupDto.builder()
                .name("Slugger")
                .handle("@Slugger")
                .email("Slugger@example.com")
                .password("Test1234!")
                .confirmPassword("Test1234!")
                .favoriteTeam("LG 트윈스")
                .build();

        assertThrows(DuplicateHandleException.class, () -> userService.saveUser(signupDto));
    }

    // --- getConnectedProviders ---

    @Test
    void getConnectedProviders_returnsLinkedProviderList() {
        UserEntity user = baseUser(null);
        UserProvider kakao = buildProvider(user, "kakao");
        kakao.setEmail("user@kakao.com");
        kakao.setConnectedAt(Instant.parse("2026-01-15T09:00:00Z"));
        when(userProviderRepository.findByUserId(1L)).thenReturn(List.of(kakao));

        List<UserProviderDto> result = userService.getConnectedProviders(1L);

        assertEquals(1, result.size());
        assertEquals("kakao", result.get(0).getProvider());
        assertEquals("user@kakao.com", result.get(0).getEmail());
    }

    // --- isSocialVerified ---

    @Test
    void isSocialVerified_trueWhenKakaoLinked() {
        UserEntity user = baseUser(null);
        when(userProviderRepository.findByUserId(1L))
                .thenReturn(List.of(buildProvider(user, "kakao")));

        assertTrue(userService.isSocialVerified(1L));
    }

    @Test
    void isSocialVerified_falseWhenOnlyGoogleLinked() {
        UserEntity user = baseUser(null);
        when(userProviderRepository.findByUserId(1L))
                .thenReturn(List.of(buildProvider(user, "google")));

        assertFalse(userService.isSocialVerified(1L));
    }

    // --- isEmailExists / getUserIdByEmail ---

    @Test
    void isEmailExists_returnsTrueWhenExists() {
        when(userRepository.existsByEmail("test@example.com")).thenReturn(true);
        assertTrue(userService.isEmailExists("test@example.com"));
    }

    @Test
    void getUserIdByEmail_returnsIdWhenFound() {
        UserEntity user = baseUser(null);
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));

        assertEquals(1L, userService.getUserIdByEmail("user@example.com"));
    }

    @Test
    void getUserIdByEmail_throwsWhenNotFound() {
        when(userRepository.findByEmail("missing@example.com")).thenReturn(Optional.empty());

        assertThrows(UserNotFoundException.class,
                () -> userService.getUserIdByEmail("missing@example.com"));
    }

    // --- helpers ---

    private UserProvider buildProvider(UserEntity user, String provider) {
        return UserProvider.builder()
                .id(1L)
                .user(user)
                .provider(provider)
                .providerId(provider + "_id_123")
                .connectedAt(Instant.now())
                .build();
    }

    @Test
    void signUp_createsNewUserWithEncodedPassword() {
        UserDto dto = UserDto.builder()
                .name("tester")
                .handle("@newbie")
                .email("NEW@Example.com")
                .password("raw-password")
                .favoriteTeam(null)
                .provider("LOCAL")
                .build();

        when(userRepository.findByEmail("new@example.com")).thenReturn(Optional.empty());
        when(userRepository.existsByHandle("@newbie")).thenReturn(false);
        when(bCryptPasswordEncoder.encode("raw-password")).thenReturn("ENCODED");
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        userService.signUp(dto);

        verify(bCryptPasswordEncoder).encode("raw-password");
        verify(userRepository).save(any(UserEntity.class));
    }

    @Test
    void signUp_evictsPreviouslyCachedMissingLoginEmail() {
        when(userRepository.findLoginPasswordByEmail("new@example.com")).thenReturn(Optional.empty());
        when(userRepository.findByEmail("new@example.com")).thenReturn(Optional.empty());
        when(userRepository.existsByHandle("@newbie")).thenReturn(false);
        when(bCryptPasswordEncoder.encode("raw-password")).thenReturn("ENCODED");
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("NEW@example.com", "raw-password"));

        UserDto dto = UserDto.builder()
                .name("tester")
                .handle("@newbie")
                .email("NEW@Example.com")
                .password("raw-password")
                .favoriteTeam(null)
                .provider("LOCAL")
                .build();
        userService.signUp(dto);

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("new@example.com", "raw-password"));

        verify(userRepository, times(2)).findLoginPasswordByEmail("new@example.com");
        verify(bCryptPasswordEncoder, times(2)).matches("raw-password", null);
        verify(userRepository).save(any(UserEntity.class));
    }

    @Test
    void signUpInvalidatesMissingLoginCacheAfterTransactionCommit() {
        when(userRepository.findLoginPasswordByEmail("new@example.com")).thenReturn(Optional.empty());
        when(userRepository.findByEmail("new@example.com")).thenReturn(Optional.empty());
        when(userRepository.existsByHandle("@newbie")).thenReturn(false);
        when(bCryptPasswordEncoder.encode("raw-password")).thenReturn("ENCODED");
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("new@example.com", "raw-password"));

        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            UserDto dto = UserDto.builder()
                    .name("tester")
                    .handle("@newbie")
                    .email("NEW@Example.com")
                    .password("raw-password")
                    .favoriteTeam(null)
                    .provider("LOCAL")
                    .build();
            userService.signUp(dto);

            assertThrows(InvalidCredentialsException.class,
                    () -> userService.authenticateAndGetToken("new@example.com", "raw-password"));
            verify(userRepository, times(1)).findLoginPasswordByEmail("new@example.com");

            for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
                synchronization.afterCommit();
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("new@example.com", "raw-password"));
        verify(userRepository, times(2)).findLoginPasswordByEmail("new@example.com");
    }

    @Test
    void inFlightMissingLoginCannotRepopulateCacheAfterSignup() throws Exception {
        CountDownLatch missingLookupStarted = new CountDownLatch(1);
        CountDownLatch allowMissingLookupToReturn = new CountDownLatch(1);
        AtomicBoolean pauseFirstLookup = new AtomicBoolean(true);
        UserEntity createdUser = baseUser(null);
        createdUser.setEmail("new@example.com");
        createdUser.setPassword("ENCODED");
        createdUser.setEnabled(true);
        createdUser.setLocked(false);

        when(userRepository.findLoginPasswordByEmail("new@example.com")).thenAnswer(invocation -> {
            if (pauseFirstLookup.getAndSet(false)) {
                missingLookupStarted.countDown();
                if (!allowMissingLookupToReturn.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to release the missing-account lookup");
                }
                return Optional.empty();
            }
            return Optional.of(loginPassword("ENCODED"));
        });
        when(userRepository.findByEmail("new@example.com"))
                .thenReturn(Optional.empty(), Optional.of(createdUser));
        when(userRepository.existsByHandle("@newbie")).thenReturn(false);
        when(bCryptPasswordEncoder.encode("raw-password")).thenReturn("ENCODED");
        lenient().when(bCryptPasswordEncoder.matches("raw-password", null)).thenReturn(false);
        when(bCryptPasswordEncoder.matches("raw-password", "ENCODED")).thenReturn(true);
        lenient().when(bCryptPasswordEncoder.matches("raw-password", dummyBcryptPasswordHashes().get(10)))
                .thenReturn(false);
        lenient().when(bCryptPasswordEncoder.matches("raw-password", dummyBcryptPasswordHashes().get(12)))
                .thenReturn(false);
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(jwtUtil.getAccessTokenExpirationTime()).thenReturn(600_000L);
        when(jwtUtil.createJwt(eq("new@example.com"), eq("ROLE_USER"), eq(1L), anyLong(), any()))
                .thenReturn("access-token");
        when(authSessionService.issueRefreshToken(eq("new@example.com"), eq("ROLE_USER"), eq(1L), any(), any()))
                .thenReturn("refresh-token");

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> missingLogin = executor.submit(() -> assertThrows(
                    InvalidCredentialsException.class,
                    () -> userService.authenticateAndGetToken("NEW@example.com", "raw-password")));
            assertTrue(missingLookupStarted.await(5, TimeUnit.SECONDS));

            UserDto dto = UserDto.builder()
                    .name("tester")
                    .handle("@newbie")
                    .email("NEW@Example.com")
                    .password("raw-password")
                    .favoriteTeam(null)
                    .provider("LOCAL")
                    .build();
            userService.signUp(dto);

            allowMissingLookupToReturn.countDown();
            missingLogin.get(5, TimeUnit.SECONDS);

            assertDoesNotThrow(() -> userService.authenticateAndGetToken("new@example.com", "raw-password"));
            verify(userRepository, times(2)).findLoginPasswordByEmail("new@example.com");
        } finally {
            allowMissingLookupToReturn.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void signUp_createsUnverifiedUserEvenWhenClientClaimsSocialProvider() {
        UserDto dto = UserDto.builder()
                .name("tester")
                .handle("@spoofed")
                .email("spoof@example.com")
                .password("raw-password")
                .provider("google")
                .providerId("client-supplied")
                .build();

        when(userRepository.findByEmail("spoof@example.com")).thenReturn(Optional.empty());
        when(userRepository.existsByHandle("@spoofed")).thenReturn(false);
        when(bCryptPasswordEncoder.encode("raw-password")).thenReturn("ENCODED");
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        userService.signUp(dto);

        org.mockito.ArgumentCaptor<UserEntity> captor = org.mockito.ArgumentCaptor.forClass(UserEntity.class);
        verify(userRepository).save(captor.capture());
        org.junit.jupiter.api.Assertions.assertFalse(captor.getValue().isEmailVerified());
        org.junit.jupiter.api.Assertions.assertNull(captor.getValue().getEmailVerifiedAt());
        // 클라이언트가 보낸 provider/providerId 는 저장하지 않는다.
        assertEquals("LOCAL", captor.getValue().getProvider());
        org.junit.jupiter.api.Assertions.assertNull(captor.getValue().getProviderId());
    }

    @Test
    void signUp_rejectsProviderLinkingForExistingUnverifiedAccount() {
        UserDto dto = UserDto.builder()
                .name("tester")
                .handle("@again")
                .email("pending@example.com")
                .password("raw-password")
                .provider("KAKAO")
                .providerId("kakao-client-supplied")
                .build();

        UserEntity existing = UserEntity.builder()
                .id(8L)
                .email("pending@example.com")
                .password("already-encoded")
                .provider("LOCAL")
                .emailVerified(false)
                .build();
        when(userRepository.findByEmail("pending@example.com")).thenReturn(Optional.of(existing));

        assertThrows(DuplicateEmailException.class, () -> userService.signUp(dto));

        verify(userRepository, never()).save(any(UserEntity.class));
        assertEquals("LOCAL", existing.getProvider());
        org.junit.jupiter.api.Assertions.assertNull(existing.getProviderId());
    }

    @Test
    void authenticateAndGetToken_rejectsUnverifiedEmailWithDedicatedCode() {
        // 기본값은 false(프론트 배포 때 env 로 켬)이므로 이 테스트는 명시적으로 켠다.
        org.springframework.test.util.ReflectionTestUtils.setField(userService, "emailVerificationRequired", true);
        UserEntity user = baseUser(null);
        user.setPassword("ENCODED");
        user.setEnabled(true);
        user.setLocked(false);
        user.setEmailVerified(false);

        when(userRepository.findLoginPasswordByEmail("user@example.com")).thenReturn(Optional.of(loginPassword("ENCODED")));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("raw-password", "ENCODED")).thenReturn(true);

        com.example.common.exception.EmailNotVerifiedException exception = assertThrows(
                com.example.common.exception.EmailNotVerifiedException.class,
                () -> userService.authenticateAndGetToken("User@example.com", "raw-password"));

        assertEquals("EMAIL_NOT_VERIFIED", exception.getCode());
        assertEquals(org.springframework.http.HttpStatus.FORBIDDEN, exception.getStatus());
        verify(loginAttemptService, never()).recordFailedAttempt(any(), any(), any());
        verify(loginAttemptService, never()).recordSuccessfulLogin(any(), any());
        verify(jwtUtil, never()).createJwt(any(), any(), any(), anyLong(), any());
        verify(authSessionService, never()).issueRefreshToken(any(), any(), any(), any(), any());
    }

    @Test
    void authenticateAndGetToken_unverifiedUserWithWrongPasswordStillGetsGenericError() {
        org.springframework.test.util.ReflectionTestUtils.setField(userService, "emailVerificationRequired", true);
        UserEntity user = baseUser(null);
        user.setPassword("ENCODED");
        user.setEnabled(true);
        user.setEmailVerified(false);

        when(userRepository.findLoginPasswordByEmail("user@example.com")).thenReturn(Optional.of(loginPassword("ENCODED")));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("wrong", "ENCODED")).thenReturn(false);

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "wrong"));
    }

    @Test
    void signUp_throwsDuplicateEmail_whenLocalAccountExists() {
        UserDto dto = UserDto.builder()
                .name("tester")
                .handle("@newbie")
                .email("dup@example.com")
                .password("raw-password")
                .provider("LOCAL")
                .build();

        UserEntity existing = UserEntity.builder()
                .id(7L)
                .email("dup@example.com")
                .password("already-encoded")
                .provider("LOCAL")
                .build();
        when(userRepository.findByEmail("dup@example.com")).thenReturn(Optional.of(existing));

        assertThrows(DuplicateEmailException.class, () -> userService.signUp(dto));
        verify(userRepository, never()).save(any(UserEntity.class));
    }

    @Test
    void signUp_throwsDuplicateEmail_andDoesNotMutateExistingAccount_whenSocialProviderSupplied() {
        // 회귀 테스트: 비로그인 회원가입 요청이 기존 LOCAL 계정의 provider 를 바꾸면 안 된다.
        UserDto dto = UserDto.builder()
                .name("attacker")
                .handle("@attacker")
                .email("victim@example.com")
                .password("raw-password")
                .provider("GOOGLE")
                .providerId("attacker-google-id")
                .build();

        UserEntity existing = UserEntity.builder()
                .id(7L)
                .email("victim@example.com")
                .password("already-encoded")
                .provider("LOCAL")
                .build();
        when(userRepository.findByEmail("victim@example.com")).thenReturn(Optional.of(existing));

        assertThrows(DuplicateEmailException.class, () -> userService.signUp(dto));

        verify(userRepository, never()).save(any(UserEntity.class));
        assertEquals("LOCAL", existing.getProvider());
        assertNull(existing.getProviderId());
    }

    @Test
    void signupDtoToUserDto_alwaysForcesLocalProvider() {
        var signupDto = com.example.auth.dto.SignupDto.builder()
                .name("tester")
                .handle("@tester")
                .email("tester@example.com")
                .password("Test1234!")
                .confirmPassword("Test1234!")
                .build();

        UserDto userDto = signupDto.toUserDto();

        assertEquals("LOCAL", userDto.getProvider());
        assertNull(userDto.getProviderId());
    }

    @Test
    void authenticateAndGetToken_returnsTokens_onValidCredentials() {
        UserEntity user = baseUser(null);
        user.setPassword("ENCODED");
        user.setEnabled(true);
        user.setLocked(false);

        when(userRepository.findLoginPasswordByEmail("user@example.com")).thenReturn(Optional.of(loginPassword("ENCODED")));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("raw-password", "ENCODED")).thenReturn(true);
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(jwtUtil.getAccessTokenExpirationTime()).thenReturn(600_000L);
        when(jwtUtil.createJwt(eq("user@example.com"), eq("ROLE_USER"), eq(1L), anyLong(), any()))
                .thenReturn("access-token");
        when(authSessionService.issueRefreshToken(eq("user@example.com"), eq("ROLE_USER"), eq(1L), any(), any()))
                .thenReturn("refresh-token");

        UserService.LoginResult result = userService.authenticateAndGetToken("USER@example.com", "raw-password");

        assertEquals("access-token", result.accessToken());
        assertEquals("refresh-token", result.refreshToken());
        assertEquals(1L, result.profileData().get("id"));
        verify(loginAttemptService).enforceBeforeAuthentication(eq("user@example.com"), isNull(), isNull());
        verify(loginAttemptService).recordSuccessfulLogin(eq("user@example.com"), isNull());
        verify(accountSecurityService).handleSuccessfulLoginAsync(eq(user), any());
        verify(accountSecurityService, never()).handleSuccessfulLogin(eq(user), any());
        verify(bCryptPasswordEncoder).matches("raw-password", "ENCODED");
    }

    @Test
    void authenticateAndGetToken_throwsInvalidCredentials_onBadPassword() {
        UserEntity user = baseUser(null);
        String storedHash = bcryptHash(10);
        user.setPassword(storedHash);
        user.setEnabled(true);

        when(userRepository.findLoginPasswordByEmail("user@example.com"))
                .thenReturn(Optional.of(loginPassword(storedHash)));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("wrong", storedHash)).thenReturn(false);
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "wrong"));
        verifyFailedPasswordChecks(
                "wrong", 1, storedHash, "{argon2}dummy", dummyBcryptPasswordHashes().get(12));
        verify(loginAttemptService).recordFailedAttempt(eq("user@example.com"), eq(user), isNull());
        verify(jwtUtil, never()).createJwt(any(), any(), any(), anyLong(), any());
        verify(authSessionService, never()).issueRefreshToken(any(), any(), any(), any(), any());
    }

    @Test
    void authenticateAndGetToken_runsPasswordCheckForMissingUser() {
        when(userRepository.findLoginPasswordByEmail("missing@example.com")).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        InvalidCredentialsException exception = assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("missing@example.com", "raw-password"));
        InvalidCredentialsException second = assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("missing@example.com", "raw-password"));

        assertEquals("INVALID_CREDENTIALS", exception.getCode());
        assertEquals("INVALID_CREDENTIALS", second.getCode());
        verify(userRepository, times(1)).findLoginPasswordByEmail("missing@example.com");
        verify(loginAttemptService, times(2)).recordFailedAttempt(eq("missing@example.com"), isNull(), isNull());
        verifyFailedPasswordChecks(
                "raw-password",
                2,
                "{argon2}dummy",
                dummyBcryptPasswordHashes().get(10),
                dummyBcryptPasswordHashes().get(12));
        verify(userRepository, never()).findByEmail("missing@example.com");
        verify(jwtUtil, never()).createJwt(any(), any(), any(), anyLong(), any());
        verify(authSessionService, never()).issueRefreshToken(any(), any(), any(), any(), any());
        verify(userRepository, never()).save(any(UserEntity.class));
    }

    @Test
    void authenticateAndGetToken_runsPasswordCheckForOAuthOnlyUser() {
        UserEntity user = baseUser(null);
        user.setPassword(null);
        user.setEnabled(true);
        user.setLocked(false);

        when(userRepository.findLoginPasswordByEmail("user@example.com")).thenReturn(Optional.of(loginPassword(null)));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        InvalidCredentialsException exception = assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "raw-password"));

        assertEquals("INVALID_CREDENTIALS", exception.getCode());
        verifyFailedPasswordChecks(
                "raw-password",
                1,
                "{argon2}dummy",
                dummyBcryptPasswordHashes().get(10),
                dummyBcryptPasswordHashes().get(12));
        verify(jwtUtil, never()).createJwt(any(), any(), any(), anyLong(), any());
        verify(authSessionService, never()).issueRefreshToken(any(), any(), any(), any(), any());
        verify(userRepository, never()).save(any(UserEntity.class));
    }

    @Test
    void authenticateAndGetToken_balancesPasswordChecksForLegacyBcryptFailure() {
        UserEntity user = baseUser(null);
        String storedHash = bcryptHash(10);
        user.setPassword(storedHash);
        user.setEnabled(true);

        when(userRepository.findLoginPasswordByEmail("user@example.com"))
                .thenReturn(Optional.of(loginPassword(storedHash)));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("wrong", storedHash)).thenReturn(false);
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "wrong"));

        verifyFailedPasswordChecks(
                "wrong", 1, storedHash, "{argon2}dummy", dummyBcryptPasswordHashes().get(12));
    }

    @Test
    void authenticateAndGetToken_balancesPasswordChecksForDefaultBcryptFailure() {
        UserEntity user = baseUser(null);
        String storedHash = bcryptHash(12);
        user.setPassword(storedHash);
        user.setEnabled(true);

        when(userRepository.findLoginPasswordByEmail("user@example.com"))
                .thenReturn(Optional.of(loginPassword(storedHash)));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("wrong", storedHash)).thenReturn(false);
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "wrong"));

        verifyFailedPasswordChecks(
                "wrong", 1, storedHash, "{argon2}dummy", dummyBcryptPasswordHashes().get(10));
    }

    @Test
    void authenticateAndGetToken_balancesPasswordChecksForArgon2Failure() {
        UserEntity user = baseUser(null);
        user.setPassword("{argon2}ENCODED");
        user.setEnabled(true);

        when(userRepository.findLoginPasswordByEmail("user@example.com"))
                .thenReturn(Optional.of(loginPassword("{argon2}ENCODED")));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("wrong", "{argon2}ENCODED")).thenReturn(false);
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "wrong"));

        verifyFailedPasswordChecks(
                "wrong",
                1,
                "{argon2}ENCODED",
                dummyBcryptPasswordHashes().get(10),
                dummyBcryptPasswordHashes().get(12));
    }

    @Test
    void authenticateAndGetToken_usesGenericFailureWorkloadForMalformedBcryptHash() {
        UserEntity user = baseUser(null);
        String malformedHash = "{bcrypt}$2a$10$synthetic-hash";
        String rawPassword = "__never_match_placeholder__";
        user.setPassword(malformedHash);
        user.setEnabled(true);

        when(userRepository.findLoginPasswordByEmail("user@example.com"))
                .thenReturn(Optional.of(loginPassword(malformedHash)));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");
        when(bCryptPasswordEncoder.matches(rawPassword, "{argon2}dummy")).thenReturn(true);

        assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", rawPassword));

        verifyFailedPasswordChecks(
                rawPassword,
                1,
                "{argon2}dummy",
                dummyBcryptPasswordHashes().get(10),
                dummyBcryptPasswordHashes().get(12));
        verify(bCryptPasswordEncoder, never()).matches(rawPassword, malformedHash);
    }

    @Test
    void authenticateAndGetToken_runsPasswordCheckForDisabledUser() {
        UserEntity user = baseUser(null);
        String storedHash = bcryptHash(10);
        user.setPassword(storedHash);
        user.setEnabled(false);
        user.setLocked(false);

        when(userRepository.findLoginPasswordByEmail("user@example.com"))
                .thenReturn(Optional.of(loginPassword(storedHash)));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("raw-password", storedHash)).thenReturn(true);
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        InvalidCredentialsException exception = assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "raw-password"));

        assertEquals("INVALID_CREDENTIALS", exception.getCode());
        verifyFailedPasswordChecks(
                "raw-password", 1, storedHash, "{argon2}dummy", dummyBcryptPasswordHashes().get(12));
        verify(jwtUtil, never()).createJwt(any(), any(), any(), anyLong(), any());
        verify(authSessionService, never()).issueRefreshToken(any(), any(), any(), any(), any());
        verify(userRepository, never()).save(any(UserEntity.class));
    }

    @Test
    void authenticateAndGetToken_runsPasswordCheckForLockedUser() {
        UserEntity user = baseUser(null);
        String storedHash = bcryptHash(10);
        user.setPassword(storedHash);
        user.setEnabled(true);
        user.setLocked(true);
        user.setLockExpiresAt(null);

        when(userRepository.findLoginPasswordByEmail("user@example.com"))
                .thenReturn(Optional.of(loginPassword(storedHash)));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("raw-password", storedHash)).thenReturn(true);
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        InvalidCredentialsException exception = assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "raw-password"));

        assertEquals("INVALID_CREDENTIALS", exception.getCode());
        verifyFailedPasswordChecks(
                "raw-password", 1, storedHash, "{argon2}dummy", dummyBcryptPasswordHashes().get(12));
        verify(jwtUtil, never()).createJwt(any(), any(), any(), anyLong(), any());
        verify(authSessionService, never()).issueRefreshToken(any(), any(), any(), any(), any());
        verify(userRepository, never()).save(any(UserEntity.class));
    }

    @Test
    void authenticateAndGetToken_runsPasswordCheckForPendingDeletionUser() {
        UserEntity user = baseUser(null);
        String storedHash = bcryptHash(10);
        user.setPassword(storedHash);
        user.setEnabled(true);
        user.setLocked(false);
        user.setPendingDeletion(true);

        when(userRepository.findLoginPasswordByEmail("user@example.com"))
                .thenReturn(Optional.of(loginPassword(storedHash)));
        when(userRepository.findByEmail("user@example.com")).thenReturn(Optional.of(user));
        when(bCryptPasswordEncoder.matches("raw-password", storedHash)).thenReturn(true);
        ReflectionTestUtils.setField(userService, "dummyPasswordHash", "{argon2}dummy");

        InvalidCredentialsException exception = assertThrows(InvalidCredentialsException.class,
                () -> userService.authenticateAndGetToken("user@example.com", "raw-password"));

        assertEquals("INVALID_CREDENTIALS", exception.getCode());
        verifyFailedPasswordChecks(
                "raw-password", 1, storedHash, "{argon2}dummy", dummyBcryptPasswordHashes().get(12));
        verify(jwtUtil, never()).createJwt(any(), any(), any(), anyLong(), any());
        verify(authSessionService, never()).issueRefreshToken(any(), any(), any(), any(), any());
        verify(userRepository, never()).save(any(UserEntity.class));
    }

    @Test
    void findUserById_returnsEntity_whenPresent() {
        UserEntity user = baseUser(null);
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));

        UserEntity result = userService.findUserById(1L);

        assertEquals(1L, result.getId());
        assertEquals("user@example.com", result.getEmail());
    }

    @Test
    void findUserHandlesByIdsLoadsDistinctIdsInOneBatch() {
        UserEntity first = UserEntity.builder().id(10L).handle("@first").build();
        UserEntity second = UserEntity.builder().id(20L).handle("@second").build();
        when(userRepository.findAllById(List.of(10L, 20L))).thenReturn(List.of(first, second));

        assertEquals(
                java.util.Map.of(10L, "@first", 20L, "@second"),
                userService.findUserHandlesByIds(List.of(10L, 10L, 20L)));

        verify(userRepository).findAllById(List.of(10L, 20L));
    }

    @Test
    void findUserHandlesByIdsKeepsMissingUserFailureSemantics() {
        UserEntity existing = UserEntity.builder().id(10L).handle("@first").build();
        when(userRepository.findAllById(List.of(10L, 20L))).thenReturn(List.of(existing));

        assertThrows(
                UserNotFoundException.class,
                () -> userService.findUserHandlesByIds(List.of(10L, 20L)));
    }

    @Test
    void findUserById_throwsUserNotFound_whenMissing() {
        when(userRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(UserNotFoundException.class, () -> userService.findUserById(999L));
    }

    private UserRepository.LoginPasswordProjection loginPassword(String password) {
        return new UserRepository.LoginPasswordProjection() {
            @Override
            public Long getId() {
                return 1L;
            }

            @Override
            public String getPassword() {
                return password;
            }
        };
    }

    private void verifyFailedPasswordChecks(
            String rawPassword,
            int occurrencesPerHash,
            String... expectedHashes) {
        ArgumentCaptor<String> passwordHashCaptor = ArgumentCaptor.forClass(String.class);
        verify(bCryptPasswordEncoder, times(occurrencesPerHash * expectedHashes.length))
                .matches(eq(rawPassword), passwordHashCaptor.capture());
        for (String expectedHash : expectedHashes) {
            assertEquals(
                    occurrencesPerHash,
                    passwordHashCaptor.getAllValues().stream().filter(expectedHash::equals).count());
        }
    }

    private String bcryptHash(int strength) {
        return "{bcrypt}" + new BCryptPasswordEncoder(strength).encode("stored-password");
    }

    @SuppressWarnings("unchecked")
    private java.util.Map<Integer, String> dummyBcryptPasswordHashes() {
        return (java.util.Map<Integer, String>) ReflectionTestUtils.getField(
                userService, "dummyBcryptPasswordHashes");
    }

    private UserEntity baseUser(String profileImageUrl) {
        TeamEntity defaultTeam = TeamEntity.builder()
                .teamId("doosan")
                .teamName("두산 베어스")
                .teamShortName("두산")
                .city("서울")
                .stadiumName("잠실야구장")
                .foundedYear(1)
                .isActive(true)
                .build();

        return UserEntity.builder()
                .id(1L)
                .uniqueId(UUID.randomUUID())
                .name("originalName")
                .handle("@user")
                .email("user@example.com")
                .profileImageUrl(profileImageUrl)
                .role("ROLE_USER")
                .favoriteTeam(defaultTeam)
                .bio("old bio")
                .emailVerified(true)
                .build();
    }
}
