package com.example.profile.storage.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;

import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.InternalServerBusinessException;
import com.example.common.exception.NotFoundBusinessException;
import com.example.media.service.MediaObjectKeyGuard;
import com.example.media.service.MediaBackfillReferenceCommitService;
import com.example.profile.storage.validator.ProfileImageValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.mock.web.MockMultipartFile;
import reactor.core.publisher.Mono;

@ExtendWith(MockitoExtension.class)
class ProfileImageServiceTest {

    @Mock
    private StorageStrategy storageStrategy;

    @Mock
    private StorageConfig config;

    @Mock
    private ProfileImageValidator validator;

    @Mock
    private UserRepository userRepository;

    @Mock
    private com.example.common.image.ImageUtil imageUtil;

    @Mock
    private com.example.common.image.ImageOptimizationMetricsService metricsService;

    @Mock
    private MultipartFile multipartFile;

    @Mock
    private CacheManager cacheManager;

    @Mock
    private Cache signedUrlCache;

    @Mock
    private MediaObjectKeyGuard mediaObjectKeyGuard;

    @Mock
    private MediaBackfillReferenceCommitService profileReferenceCommitService;

    @InjectMocks
    private ProfileImageService profileImageService;

    @BeforeEach
    void setUp() {
        lenient().when(config.getSignedUrlTtlSeconds()).thenReturn(518400);
        lenient().when(cacheManager.getCache("signedUrls")).thenReturn(signedUrlCache);
    }

    @Test
    void uploadProfileImageDoesNotLogFilenameWhenRequestIsRejected() {
        String filename = "private-profile-filename-sentinel.png";
        MultipartFile file = new MockMultipartFile("file", filename, "image/png", new byte[] {1});
        Logger logger = (Logger) LoggerFactory.getLogger(ProfileImageService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThrows(BadRequestBusinessException.class,
                    () -> profileImageService.uploadProfileImage(null, file));
            assertThat(appender.list)
                    .extracting(ILoggingEvent::getFormattedMessage)
                    .noneMatch(message -> message.contains(filename));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    @DisplayName("프로필 저장 경로 정규화는 signed URL을 canonical key로 변환한다")
    void normalizeProfileStoragePath_extractsCanonicalKeyFromSignedUrl() {
        when(config.getProfileBucket()).thenReturn("profile-images");

        String normalized = profileImageService.normalizeProfileStoragePath(
                "https://cdn.example.com/profile-images/profiles/7/avatar.webp?signature=abc");

        assertThat(normalized).isEqualTo("profiles/7/avatar.webp");
    }

    @Test
    @DisplayName("프로필 수정은 다른 사용자의 legacy profile key를 거부한다")
    void normalizeProfileStoragePathForUser_rejectsCrossOwnerLegacyPath() {
        doThrow(new BadRequestBusinessException("MEDIA_ASSET_NOT_FOUND", "업로드를 다시 완료한 뒤 저장해주세요."))
                .when(mediaObjectKeyGuard)
                .requireProfileWriteKey("profiles/99/avatar.webp", 7L);

        BadRequestBusinessException ex = assertThrows(
                BadRequestBusinessException.class,
                () -> profileImageService.normalizeProfileStoragePathForUser(7L, "profiles/99/avatar.webp"));

        assertThat(ex.getCode()).isEqualTo("MEDIA_ASSET_NOT_FOUND");
    }

    @Test
    @DisplayName("프로필 수정은 임의 외부 URL 저장을 거부한다")
    void normalizeProfileStoragePathForUser_rejectsExternalUrlForSelfServiceUpdate() {
        doThrow(new BadRequestBusinessException("MEDIA_ASSET_NOT_FOUND", "업로드를 다시 완료한 뒤 저장해주세요."))
                .when(mediaObjectKeyGuard)
                .requireProfileWriteKey("https://images.example/avatar.webp", 7L);

        BadRequestBusinessException ex = assertThrows(
                BadRequestBusinessException.class,
                () -> profileImageService.normalizeProfileStoragePathForUser(7L, "https://images.example/avatar.webp"));

        assertThat(ex.getCode()).isEqualTo("MEDIA_ASSET_NOT_FOUND");
    }

    @Test
    @DisplayName("owner-aware 프로필 URL 생성은 다른 사용자의 legacy profile key를 서명하지 않는다")
    void getProfileImageUrlForUser_doesNotSignCrossOwnerLegacyPath() {
        String resolved = profileImageService.getProfileImageUrlForUser(7L, "profiles/99/avatar.webp");

        assertThat(resolved).isNull();
        verify(storageStrategy, never()).getUrl(any(), any(), anyInt());
    }

    @Test
    @DisplayName("owner-aware 프로필 URL 생성은 본인의 legacy profile key를 서명한다")
    void getProfileImageUrlForUser_signsOwnedLegacyPath() {
        when(config.getProfileBucket()).thenReturn("profile-images");
        when(mediaObjectKeyGuard.canReadProfileKey("profiles/7/avatar.webp", 7L, true)).thenReturn(true);
        when(storageStrategy.getUrl("profile-images", "profiles/7/avatar.webp", 518400))
                .thenReturn(Mono.just("https://signed.example/profiles/7/avatar.webp"));

        String resolved = profileImageService.getProfileImageUrlForUser(7L, "profiles/7/avatar.webp");

        assertThat(resolved).isEqualTo("https://signed.example/profiles/7/avatar.webp");
        verify(storageStrategy).getUrl("profile-images", "profiles/7/avatar.webp", 518400);
    }

    @Test
    @DisplayName("owner-aware 프로필 URL 생성은 managed asset 검증 실패 시 서명하지 않는다")
    void getProfileImageUrlForUser_doesNotSignManagedPathWhenLedgerRejects() {
        when(mediaObjectKeyGuard.canReadProfileKey("media/profile/7/avatar.webp", 7L, true)).thenReturn(false);

        String resolved = profileImageService.getProfileImageUrlForUser(7L, "media/profile/7/avatar.webp");

        assertThat(resolved).isNull();
        verify(storageStrategy, never()).getUrl(any(), any(), anyInt());
    }

    @Test
    @DisplayName("프로필 수정 정규화는 외부 소셜 URL도 거부한다")
    void normalizeProfileStoragePathForUser_rejectsExternalSocialUrlForSelfServiceUpdate() {
        doThrow(new BadRequestBusinessException("MEDIA_ASSET_NOT_FOUND", "업로드를 다시 완료한 뒤 저장해주세요."))
                .when(mediaObjectKeyGuard)
                .requireProfileWriteKey("https://k.kakaocdn.net/dn/profile_110x110.png", 7L);

        BadRequestBusinessException ex = assertThrows(
                BadRequestBusinessException.class,
                () -> profileImageService.normalizeProfileStoragePathForUser(
                        7L,
                        "https://k.kakaocdn.net/dn/profile_110x110.png"));

        assertThat(ex.getCode()).isEqualTo("MEDIA_ASSET_NOT_FOUND");
    }

    @Test
    @DisplayName("owner-aware 프로필 URL 생성은 외부 소셜 URL 표시를 유지한다")
    void getProfileImageUrlForUser_preservesExternalSocialUrlForDisplay() {
        String externalUrl = "https://k.kakaocdn.net/dn/profile_110x110.png";

        String resolved = profileImageService.getProfileImageUrlForUser(7L, externalUrl);

        assertThat(resolved).isEqualTo("https://k.kakaocdn.net/dn/profile_640x640.png");
        verify(storageStrategy, never()).getUrl(any(), any(), anyInt());
    }

    @Test
    @DisplayName("owner-aware 프로필 정규화는 다른 사용자의 내부 media/profile 키를 거부한다")
    void normalizeProfileStoragePathForUser_rejectsUnownedManagedKey() {
        doThrow(new BadRequestBusinessException("MEDIA_ASSET_NOT_FOUND", "업로드를 다시 완료한 뒤 저장해주세요."))
                .when(mediaObjectKeyGuard)
                .requireProfileWriteKey("media/profile/8/avatar.webp", 7L);

        BadRequestBusinessException ex = assertThrows(
                BadRequestBusinessException.class,
                () -> profileImageService.normalizeProfileStoragePathForUser(
                        7L,
                        "https://cdn.example.com/profile-images/media/profile/8/avatar.webp?signature=abc"));

        assertThat(ex.getCode()).isEqualTo("MEDIA_ASSET_NOT_FOUND");
    }

    @Test
    @DisplayName("owner-aware 프로필 정규화는 현재 사용자의 legacy profiles 키를 허용한다")
    void normalizeProfileStoragePathForUser_acceptsOwnedLegacyKey() {
        when(config.getProfileBucket()).thenReturn("profile-images");

        String normalized = profileImageService.normalizeProfileStoragePathForUser(
                7L,
                "profile-images/profiles/7/avatar.webp");

        assertThat(normalized).isEqualTo("profiles/7/avatar.webp");
    }

    @Test
    @DisplayName("프로필 업로드는 경량 조회/업데이트 경로를 사용한다")
    void uploadProfileImage_usesLightweightRepositoryMethods() throws Exception {
        // Given
        Long userId = 7L;
        String profileBucket = "profile-images";
        byte[] processedBytes = new byte[] { 1, 2, 3, 4 };
        byte[] feedProcessedBytes = new byte[] { 5, 6, 7, 8 };
        com.example.common.image.ImageUtil.ProcessedImage processedImage = new com.example.common.image.ImageUtil.ProcessedImage(
                processedBytes, "image/webp", "webp");
        com.example.common.image.ImageUtil.ProcessedImage feedProcessedImage = new com.example.common.image.ImageUtil.ProcessedImage(
                feedProcessedBytes, "image/jpeg", "jpg");

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(userRepository.existsById(userId)).thenReturn(true);
        when(userRepository.findProfileImageUrlById(userId))
                .thenReturn(java.util.Optional.of("profiles/7/old.webp"));
        when(userRepository.findProfileFeedImageUrlById(userId))
                .thenReturn(java.util.Optional.of("profiles/7/feed/old.webp"));
        when(mediaObjectKeyGuard.canReadProfileKey("profiles/7/old.webp", userId, true)).thenReturn(true);
        when(mediaObjectKeyGuard.canReadProfileKey("profiles/7/feed/old.webp", userId, true)).thenReturn(true);
        when(imageUtil.processProfileImage(multipartFile)).thenReturn(processedImage);
        when(imageUtil.processFeedProfileImage(multipartFile)).thenReturn(feedProcessedImage);
        when(storageStrategy.uploadBytes(eq(processedBytes), eq("image/webp"), eq(profileBucket), any(String.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(3, String.class)));
        when(storageStrategy.uploadBytes(eq(feedProcessedBytes), eq("image/jpeg"), eq(profileBucket), any(String.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(3, String.class)));
        when(storageStrategy.getUrl(eq(profileBucket), any(String.class), eq(518400)))
                .thenReturn(Mono.just("https://cdn.example.com/profiles/7/new.webp"));
        // When
        com.example.profile.storage.dto.ProfileImageDto dto = profileImageService.uploadProfileImage(userId, multipartFile);

        // Then
        assertThat(dto.userId()).isEqualTo(userId);
        assertThat(dto.storagePath()).startsWith("profiles/7/");
        assertThat(dto.publicUrl()).isEqualTo("https://cdn.example.com/profiles/7/new.webp");
        assertThat(dto.mimeType()).isEqualTo("image/webp");
        assertThat(dto.bytes()).isEqualTo((long) processedBytes.length);

        verify(userRepository).existsById(userId);
        verify(userRepository).findProfileImageUrlById(userId);
        verify(userRepository).findProfileFeedImageUrlById(userId);
        verify(imageUtil).processFeedProfileImage(multipartFile);
        verify(profileReferenceCommitService).commitProfile(
                eq(userId),
                eq("profiles/7/old.webp"),
                eq("profiles/7/feed/old.webp"),
                argThat(path -> path != null && path.startsWith("profiles/7/") && !path.contains("/feed-v3/")),
                argThat(path -> path != null && path.startsWith("profiles/7/feed-v3/")),
                eq(false),
                eq(java.util.List.of("profiles/7/old.webp", "profiles/7/feed/old.webp")));
        verify(userRepository, never()).updateProfileImageUrlsById(any(), any(), any());
        verify(storageStrategy, never()).delete(any(), any());
        verify(userRepository, never()).updateProfileImageUrlById(eq(userId), any(String.class));
        verify(userRepository, never()).findById(anyLong());
    }

    @Test
    @DisplayName("경량 업데이트 대상이 없으면 예외를 던진다")
    void updateUserProfileUrl_throwsWhenNoRowsUpdated() {
        // Given
        when(userRepository.updateProfileImageUrlsById(99L, "profiles/99/new.webp", null)).thenReturn(0);

        // When / Then
        NotFoundBusinessException ex = assertThrows(NotFoundBusinessException.class,
                () -> profileImageService.updateUserProfileUrl(99L, "profiles/99/new.webp"));
        assertThat(ex.getMessage()).isEqualTo("사용자를 찾을 수 없습니다.");
        assertThat(ex.getCode()).isEqualTo("USER_NOT_FOUND");
    }

    @Test
    @DisplayName("외부 URL 경로가 내부 profiles 키처럼 보여도 삭제 예약하지 않는다")
    void collectLegacyProfileCleanupKeys_ignoresExternalUrlWithOwnedPath() {
        when(config.getS3Endpoint()).thenReturn("https://storage.internal");

        var keys = profileImageService.collectLegacyProfileCleanupKeys(
                7L,
                "https://social.example/profiles/7/avatar.webp",
                null,
                "profiles/7/new.webp",
                null);

        assertThat(keys).isEmpty();
    }

    @Test
    @DisplayName("설정된 스토리지 origin의 signed URL은 legacy 정리 대상으로 변환한다")
    void collectLegacyProfileCleanupKeys_acceptsTrustedStorageUrl() {
        when(config.getS3Endpoint()).thenReturn("https://storage.internal");
        when(mediaObjectKeyGuard.canReadProfileKey("profiles/7/avatar.webp", 7L, true)).thenReturn(true);

        var keys = profileImageService.collectLegacyProfileCleanupKeys(
                7L,
                "https://storage.internal/profile-images/profiles/7/avatar.webp?signature=synthetic",
                null,
                "profiles/7/new.webp",
                null);

        assertThat(keys).containsExactly("profiles/7/avatar.webp");
    }

    @Test
    @DisplayName("스토리지 URL query 안의 profiles 경로는 삭제 키로 해석하지 않는다")
    void collectLegacyProfileCleanupKeys_ignoresProfilePathInQuery() {
        when(config.getS3Endpoint()).thenReturn("https://storage.internal");

        var keys = profileImageService.collectLegacyProfileCleanupKeys(
                7L,
                "https://storage.internal/redirect?next=/profiles/7/avatar.webp",
                null,
                "profiles/7/new.webp",
                null);

        assertThat(keys).isEmpty();
    }

    @Test
    @DisplayName("cheer 피드는 legacy feed 경로를 무시하고 원본 경로로 폴백한다")
    void getProfileImageUrlForCheerFeed_ignoresLegacyFeedPath() {
        String profileBucket = "profile-images";
        String originalUrl = "https://signed.example.com/profiles/7/avatar.webp";

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(storageStrategy.exists(profileBucket, "profiles/7/feed-v3/avatar.webp"))
                .thenReturn(Mono.just(false));
        when(storageStrategy.exists(profileBucket, "profiles/7/feed-v2/avatar.webp"))
                .thenReturn(Mono.just(false));
        when(storageStrategy.getUrl(profileBucket, "profiles/7/avatar.webp", 518400))
                .thenReturn(Mono.just(originalUrl));

        String resolved = profileImageService.getProfileImageUrlForCheerFeedUnchecked(
                "profiles/7/avatar.webp",
                "profiles/7/feed/avatar.webp");

        assertThat(resolved).isEqualTo(originalUrl);
        verify(storageStrategy, never()).getUrl(profileBucket, "profiles/7/feed/avatar.webp", 518400);
    }

    @Test
    @DisplayName("cheer 피드는 저장된 feed-v3 경로를 최우선 사용한다")
    void getProfileImageUrlForCheerFeed_prefersStoredFeedV3Path() {
        String profileBucket = "profile-images";
        String feedUrl = "https://signed.example.com/profiles/7/feed-v3/avatar.webp";

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(storageStrategy.getUrl(profileBucket, "profiles/7/feed-v3/avatar.webp", 518400))
                .thenReturn(Mono.just(feedUrl));

        String resolved = profileImageService.getProfileImageUrlForCheerFeedUnchecked(
                "profiles/7/avatar.webp",
                "profiles/7/feed-v3/avatar.webp");

        assertThat(resolved).isEqualTo(feedUrl);
        verify(storageStrategy, never()).exists(eq(profileBucket), any(String.class));
    }

    @Test
    @DisplayName("cheer 피드는 저장된 feed-v2 경로를 차선으로 사용한다")
    void getProfileImageUrlForCheerFeed_prefersStoredFeedV2PathWhenFeedV3Unavailable() {
        String profileBucket = "profile-images";
        String feedUrl = "https://signed.example.com/profiles/7/feed-v2/avatar.webp";

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(storageStrategy.getUrl(profileBucket, "profiles/7/feed-v2/avatar.webp", 518400))
                .thenReturn(Mono.just(feedUrl));

        String resolved = profileImageService.getProfileImageUrlForCheerFeedUnchecked(
                "profiles/7/avatar.webp",
                "profiles/7/feed-v2/avatar.webp");

        assertThat(resolved).isEqualTo(feedUrl);
        verify(storageStrategy, never()).exists(eq(profileBucket), any(String.class));
    }

    @Test
    @DisplayName("cheer 피드는 feed-v3 후보 객체가 존재하면 해당 경로를 사용한다")
    void getProfileImageUrlForCheerFeed_usesCandidateFeedV3PathWhenAvailable() {
        String profileBucket = "profile-images";
        String feedUrl = "https://signed.example.com/profiles/7/feed-v3/avatar.webp";

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(storageStrategy.exists(profileBucket, "profiles/7/feed-v3/avatar.webp"))
                .thenReturn(Mono.just(true));
        when(storageStrategy.getUrl(profileBucket, "profiles/7/feed-v3/avatar.webp", 518400))
                .thenReturn(Mono.just(feedUrl));

        String resolved = profileImageService.getProfileImageUrlForCheerFeedUnchecked("profiles/7/avatar.webp", null);

        assertThat(resolved).isEqualTo(feedUrl);
    }

    @Test
    @DisplayName("cheer 피드는 feed-v3가 없으면 feed-v2 후보 객체를 사용한다")
    void getProfileImageUrlForCheerFeed_usesCandidateFeedV2PathWhenFeedV3Missing() {
        String profileBucket = "profile-images";
        String feedUrl = "https://signed.example.com/profiles/7/feed-v2/avatar.webp";

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(storageStrategy.exists(profileBucket, "profiles/7/feed-v3/avatar.webp"))
                .thenReturn(Mono.just(false));
        when(storageStrategy.exists(profileBucket, "profiles/7/feed-v2/avatar.webp"))
                .thenReturn(Mono.just(true));
        when(storageStrategy.getUrl(profileBucket, "profiles/7/feed-v2/avatar.webp", 518400))
                .thenReturn(Mono.just(feedUrl));

        String resolved = profileImageService.getProfileImageUrlForCheerFeedUnchecked("profiles/7/avatar.webp", null);

        assertThat(resolved).isEqualTo(feedUrl);
    }

    @Test
    @DisplayName("cheer 피드는 외부 소셜 프로필 URL을 고해상도 규칙으로 정규화한다")
    void getProfileImageUrlForCheerFeed_normalizesRemoteProfileUrl() {
        String rawUrl = "https://k.kakaocdn.net/dn/profile_110x110.png";

        String resolved = profileImageService.getProfileImageUrlForCheerFeedUnchecked(rawUrl, null);

        assertThat(resolved).isEqualTo("https://k.kakaocdn.net/dn/profile_640x640.png");
    }

    @Test
    @DisplayName("URL 재서명 실패 시 원본 URL을 반환한다")
    void getProfileImageUrl_fallbackToOriginalUrlWhenResignFails() {
        // Given
        String profileBucket = "profile-images";
        String originalUrl = "https://example.supabase.co/storage/v1/object/public/profile-images/profiles/1/avatar.webp";
        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(storageStrategy.getUrl(profileBucket, "profiles/1/avatar.webp", 518400))
                .thenReturn(Mono.error(new RuntimeException("sign failed")));

        // When
        String resolved = profileImageService.getProfileImageUrlUnchecked(originalUrl);

        // Then
        assertThat(resolved).isEqualTo(originalUrl);
        verify(storageStrategy).getUrl(profileBucket, "profiles/1/avatar.webp", 518400);
    }

    @Test
    @DisplayName("레거시 bucket prefix 경로를 정규화해서 URL을 생성한다")
    void getProfileImageUrl_normalizesBucketPrefixedPath() {
        // Given
        String profileBucket = "profile-images";
        String bucketPrefixedPath = "profile-images/profiles/7/avatar.webp";
        String signedUrl = "https://signed.example.com/profiles/7/avatar.webp";
        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(storageStrategy.getUrl(profileBucket, "profiles/7/avatar.webp", 518400))
                .thenReturn(Mono.just(signedUrl));

        // When
        String resolved = profileImageService.getProfileImageUrlUnchecked(bucketPrefixedPath);

        // Then
        assertThat(resolved).isEqualTo(signedUrl);
        verify(storageStrategy).getUrl(profileBucket, "profiles/7/avatar.webp", 518400);
    }

    @Test
    @DisplayName("Signed URL 캐시 hit 시 OCI 호출을 건너뛴다")
    void getProfileImageUrl_cacheHitSkipsStorageCall() {
        String profileBucket = "profile-images";
        String storagePath = "profiles/7/avatar.webp";
        String cachedUrl = "https://signed.example.com/profiles/7/avatar.webp?cached=1";

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(signedUrlCache.get("profile:" + storagePath, String.class)).thenReturn(cachedUrl);

        String resolved = profileImageService.getProfileImageUrlUnchecked(storagePath);

        assertThat(resolved).isEqualTo(cachedUrl);
        verify(storageStrategy, never()).getUrl(eq(profileBucket), eq(storagePath), eq(518400));
        verify(signedUrlCache, never()).put(any(), any());
    }

    @Test
    @DisplayName("Signed URL 캐시 miss 시 OCI 호출 후 캐시에 저장한다")
    void getProfileImageUrl_cacheMissPopulatesCache() {
        String profileBucket = "profile-images";
        String storagePath = "profiles/7/avatar.webp";
        String freshUrl = "https://signed.example.com/profiles/7/avatar.webp?fresh=1";

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(signedUrlCache.get("profile:" + storagePath, String.class)).thenReturn(null);
        when(storageStrategy.getUrl(profileBucket, storagePath, 518400))
                .thenReturn(Mono.just(freshUrl));

        String resolved = profileImageService.getProfileImageUrlUnchecked(storagePath);

        assertThat(resolved).isEqualTo(freshUrl);
        verify(storageStrategy).getUrl(profileBucket, storagePath, 518400);
        verify(signedUrlCache).put("profile:" + storagePath, freshUrl);
    }

    @Test
    @DisplayName("업로드 내부 예외 메시지는 외부 예외 메시지에 노출되지 않는다")
    void uploadProfileImage_masksInternalExceptionMessage() throws Exception {
        Long userId = 11L;
        String profileBucket = "profile-images";
        byte[] processedBytes = new byte[] { 7, 8, 9 };
        byte[] feedProcessedBytes = new byte[] { 3, 2, 1 };
        com.example.common.image.ImageUtil.ProcessedImage processedImage = new com.example.common.image.ImageUtil.ProcessedImage(
                processedBytes, "image/webp", "webp");
        com.example.common.image.ImageUtil.ProcessedImage feedProcessedImage = new com.example.common.image.ImageUtil.ProcessedImage(
                feedProcessedBytes, "image/jpeg", "jpg");

        when(config.getProfileBucket()).thenReturn(profileBucket);
        when(userRepository.existsById(userId)).thenReturn(true);
        when(userRepository.findProfileImageUrlById(userId)).thenReturn(java.util.Optional.empty());
        when(userRepository.findProfileFeedImageUrlById(userId)).thenReturn(java.util.Optional.empty());
        when(imageUtil.processProfileImage(multipartFile)).thenReturn(processedImage);
        when(imageUtil.processFeedProfileImage(multipartFile)).thenReturn(feedProcessedImage);
        when(storageStrategy.uploadBytes(eq(processedBytes), eq("image/webp"), eq(profileBucket), any(String.class)))
                .thenReturn(Mono.error(new RuntimeException("s3://internal/secret-path")));

        InternalServerBusinessException ex = assertThrows(InternalServerBusinessException.class,
                () -> profileImageService.uploadProfileImage(userId, multipartFile));

        assertThat(ex.getMessage()).isEqualTo("프로필 이미지 업로드 중 오류가 발생했습니다.");
        assertThat(ex.getMessage()).doesNotContain("secret-path");
        assertThat(ex.getCode()).isEqualTo("PROFILE_IMAGE_UPLOAD_FAILED");
    }
}
