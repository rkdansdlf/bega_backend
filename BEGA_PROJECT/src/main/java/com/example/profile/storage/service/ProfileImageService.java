package com.example.profile.storage.service;

import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.BusinessException;
import com.example.common.exception.InternalServerBusinessException;
import com.example.common.exception.NotFoundBusinessException;
import com.example.common.image.ImageOptimizationMetricsService;
import com.example.common.image.ImageUtil;
import com.example.media.service.MediaBackfillReferenceCommitService;
import com.example.media.service.MediaObjectKeyGuard;
import com.example.profile.storage.dto.ProfileImageDto;
import com.example.profile.storage.validator.ProfileImageValidator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * 프로필 이미지 업로드 서비스
 */
@Service
@Slf4j
public class ProfileImageService {

    private static final String FEED_V3_SEGMENT = "feed-v3";

    private final StorageStrategy storageStrategy;
    private final StorageConfig config;
    private final ProfileImageValidator validator;
    private final UserRepository userRepository;
    private final ImageUtil imageUtil;
    private final ImageOptimizationMetricsService metricsService;
    private final CacheManager cacheManager;
    private final MediaObjectKeyGuard mediaObjectKeyGuard;
    private final MediaBackfillReferenceCommitService profileReferenceCommitService;
    private final ProfileImagePathService profileImagePathService;
    private final ProfileImageUrlResolverService profileImageUrlResolverService;

    public ProfileImageService(
            StorageStrategy storageStrategy,
            StorageConfig config,
            ProfileImageValidator validator,
            UserRepository userRepository,
            ImageUtil imageUtil,
            ImageOptimizationMetricsService metricsService,
            CacheManager cacheManager,
            MediaObjectKeyGuard mediaObjectKeyGuard,
            MediaBackfillReferenceCommitService profileReferenceCommitService) {
        this(
                storageStrategy,
                config,
                validator,
                userRepository,
                imageUtil,
                metricsService,
                cacheManager,
                mediaObjectKeyGuard,
                profileReferenceCommitService,
                null,
                null);
    }

    @Autowired
    public ProfileImageService(
            StorageStrategy storageStrategy,
            StorageConfig config,
            ProfileImageValidator validator,
            UserRepository userRepository,
            ImageUtil imageUtil,
            ImageOptimizationMetricsService metricsService,
            CacheManager cacheManager,
            MediaObjectKeyGuard mediaObjectKeyGuard,
            MediaBackfillReferenceCommitService profileReferenceCommitService,
            @Nullable ProfileImagePathService profileImagePathService,
            @Nullable ProfileImageUrlResolverService profileImageUrlResolverService) {
        this.storageStrategy = storageStrategy;
        this.config = config;
        this.validator = validator;
        this.userRepository = userRepository;
        this.imageUtil = imageUtil;
        this.metricsService = metricsService;
        this.cacheManager = cacheManager;
        this.mediaObjectKeyGuard = mediaObjectKeyGuard;
        this.profileReferenceCommitService = profileReferenceCommitService;
        ProfileImagePathService resolvedPathService = profileImagePathService != null
                ? profileImagePathService
                : new ProfileImagePathService(config, mediaObjectKeyGuard);
        this.profileImagePathService = resolvedPathService;
        this.profileImageUrlResolverService = profileImageUrlResolverService != null
                ? profileImageUrlResolverService
                : new ProfileImageUrlResolverService(
                        storageStrategy,
                        config,
                        cacheManager,
                        mediaObjectKeyGuard,
                        resolvedPathService,
                        new ProfileThumbnailPresence(storageStrategy, Runnable::run));
    }

    /**
     * 프로필 이미지 업로드 (최적화된 트랜잭션 처리)
     * 1. DB 조회 (User 확인)
     * 2. 이미지 가공 및 S3 업로드 (Non-Blocking/No-Tx)
     * 3. DB 업데이트 (Tx)
     * 4. 기존 이미지 삭제 (Best-effort/Async recommended)
     */
    public ProfileImageDto uploadProfileImage(Long userId, MultipartFile file) {
        log.info("프로필 이미지 업로드 시작: userId={}", userId);
        metricsService.recordRequest("profile");
        metricsService.recordLegacyEndpoint("profile_image_upload");
        if (userId == null) {
            throw new BadRequestBusinessException("USER_ID_REQUIRED", "사용자 정보를 확인할 수 없습니다.");
        }

        // 1. 사용자 확인 + 기존 프로필 경로 경량 조회
        if (!userRepository.existsById(userId)) {
            throw new NotFoundBusinessException("USER_NOT_FOUND", "사용자를 찾을 수 없습니다.");
        }
        String oldProfileUrl = userRepository.findProfileImageUrlById(userId).orElse(null);
        String oldProfileFeedUrl = userRepository.findProfileFeedImageUrlById(userId).orElse(null);

        try {
            validator.validateProfileImage(file);
        } catch (IllegalArgumentException e) {
            metricsService.recordReject("profile", "invalid_profile_image");
            throw new BadRequestBusinessException("INVALID_PROFILE_IMAGE", e.getMessage());
        }

        // 2. 이미지 처리 및 업로드 (DB 트랜잭션 외부)
        String uploadedProfilePath = null;
        String uploadedFeedPath = null;
        try {
            // 이미지 압축 및 WebP 변환
            var processed = imageUtil.processProfileImage(file);
            var feedProcessed = imageUtil.processFeedProfileImage(file);

            String imageId = UUID.randomUUID().toString();
            String storagePath = "profiles/" + userId + "/" + imageId + "." + processed.getExtension();
            String feedStoragePath = "profiles/" + userId + "/" + FEED_V3_SEGMENT + "/" + imageId + "." + feedProcessed.getExtension();

            // 스토리지에 업로드
            uploadedProfilePath = storageStrategy
                    .uploadBytes(processed.getBytes(), processed.getContentType(), config.getProfileBucket(),
                            storagePath)
                    .map(path -> {
                        log.info("스토리지 업로드 성공: path={}", path);
                        return path;
                    })
                    .block();

            if (uploadedProfilePath == null) {
                throw new InternalServerBusinessException("PROFILE_IMAGE_UPLOAD_FAILED", "프로필 이미지 업로드 중 오류가 발생했습니다.");
            }

            // 피드 썸네일 업로드 (실패해도 기존 동작은 유지)
            try {
                uploadedFeedPath = storageStrategy
                        .uploadBytes(feedProcessed.getBytes(), feedProcessed.getContentType(), config.getProfileBucket(),
                                feedStoragePath)
                        .map(path -> {
                            log.info("프로필 썸네일 업로드 성공: path={}", path);
                            return path;
                        })
                        .block();
            } catch (Exception e) {
                log.warn("프로필 썸네일 업로드 실패. 원본 경로로 폴백합니다. userId={}, error={}", userId,
                        e.getMessage());
            }

            // 주의: uploadedPath는 버킷명이 포함될 수 있음. getUrl에는 storagePath를 넘겨야 함 (이전 버그 수정 반영)

            // URL 생성
            String profileUrl = storageStrategy
                    .getUrl(config.getProfileBucket(), storagePath, config.getSignedUrlTtlSeconds())
                    .block();

            if (profileUrl == null || profileUrl.isEmpty()) {
                throw new InternalServerBusinessException("PROFILE_IMAGE_URL_GENERATION_FAILED", "프로필 이미지 업로드 중 오류가 발생했습니다.");
            }

            // 3. 경로 변경과 legacy 객체 정리 예약을 같은 DB 트랜잭션에 기록한다.
            String profileFeedPath = uploadedFeedPath != null ? feedStoragePath : null;
            List<String> legacyCleanupKeys = collectLegacyProfileCleanupKeys(
                    userId, oldProfileUrl, oldProfileFeedUrl, storagePath, profileFeedPath);
            profileReferenceCommitService.commitProfile(
                    userId,
                    oldProfileUrl,
                    oldProfileFeedUrl,
                    storagePath,
                    profileFeedPath,
                    false,
                    legacyCleanupKeys);

            return Objects.requireNonNull(new ProfileImageDto(
                    userId,
                    storagePath,
                    profileUrl,
                    processed.getContentType(),
                    processed.getSize()));

        } catch (BusinessException e) {
            cleanupUploadedImage(uploadedProfilePath);
            cleanupUploadedImage(uploadedFeedPath);
            throw e;
        } catch (RuntimeException e) {
            log.error("프로필 이미지 업로드 실패. 롤백 처리 진행. Error: {}", e.getMessage(), e);
            cleanupUploadedImage(uploadedProfilePath);
            cleanupUploadedImage(uploadedFeedPath);
            throw new InternalServerBusinessException("PROFILE_IMAGE_UPLOAD_FAILED", "프로필 이미지 업로드 중 오류가 발생했습니다.");
        } catch (Exception e) {
            log.error("프로필 이미지 업로드 실패. 롤백 처리 진행. Error: {}", e.getMessage(), e);
            cleanupUploadedImage(uploadedProfilePath);
            cleanupUploadedImage(uploadedFeedPath);
            throw new InternalServerBusinessException("PROFILE_IMAGE_UPLOAD_FAILED", "프로필 이미지 업로드 중 오류가 발생했습니다.");
        }
    }

    public String normalizeProfileStoragePath(String pathOrUrl) {
        return profileImagePathService.normalizeProfileStoragePath(pathOrUrl);
    }

    public String normalizeProfileStoragePathForUser(Long userId, String pathOrUrl) {
        return profileImagePathService.normalizeProfileStoragePathForUser(userId, pathOrUrl);
    }

    /**
     * DB 업데이트
     */
    protected void updateUserProfileUrl(Long userId, String profilePath) {
        updateUserProfileImageUrls(userId, profilePath, null);
    }

    protected void updateUserProfileImageUrls(Long userId, String profilePath, String profileFeedImagePath) {
        int updatedRows = userRepository.updateProfileImageUrlsById(userId, profilePath, profileFeedImagePath);
        if (updatedRows == 0) {
            throw new NotFoundBusinessException("USER_NOT_FOUND", "사용자를 찾을 수 없습니다.");
        }
    }

    /**
     * 저장된 경로(path) 또는 URL을 기반으로 실제 접근 가능한 URL 반환
     */
    String getProfileImageUrlUnchecked(String pathOrUrl) {
        return profileImageUrlResolverService.getProfileImageUrlUnchecked(pathOrUrl);
    }

    @Deprecated(forRemoval = false)
    public String getProfileImageUrl(String pathOrUrl) {
        return profileImageUrlResolverService.getProfileImageUrlUnchecked(pathOrUrl);
    }

    public String getProfileImageUrlForUser(Long ownerUserId, String pathOrUrl) {
        return profileImageUrlResolverService.getProfileImageUrlForUser(ownerUserId, pathOrUrl);
    }

    /**
     * cheer 피드용 아바타 URL 반환.
     * `feed-v3`를 우선 사용하고, 없으면 `feed-v2`, 마지막으로 원본/고해상도 경로로 폴백합니다.
     */
    String getProfileImageUrlForCheerFeedUnchecked(String pathOrUrl) {
        return profileImageUrlResolverService.getProfileImageUrlForCheerFeedUnchecked(pathOrUrl);
    }

    String getProfileImageUrlForCheerFeedUnchecked(String pathOrUrl, String profileFeedImageUrl) {
        return profileImageUrlResolverService.getProfileImageUrlForCheerFeedUnchecked(pathOrUrl, profileFeedImageUrl);
    }

    public String getProfileImageUrlForCheerFeed(Long ownerUserId, String pathOrUrl, String profileFeedImageUrl) {
        return profileImageUrlResolverService.getProfileImageUrlForCheerFeed(ownerUserId, pathOrUrl, profileFeedImageUrl);
    }

    List<String> collectLegacyProfileCleanupKeys(
            Long ownerUserId,
            String oldProfilePath,
            String oldFeedPath,
            String newProfilePath,
            String newFeedPath) {
        return profileImagePathService.collectLegacyProfileCleanupKeys(
                ownerUserId, oldProfilePath, oldFeedPath, newProfilePath, newFeedPath);
    }

    private void cleanupUploadedImage(String uploadedPath) {
        if (uploadedPath == null) {
            return;
        }

        try {
            storageStrategy.delete(config.getProfileBucket(), uploadedPath).block();
        } catch (Exception ex) {
            log.warn("롤백 이미지 삭제 실패: {}", uploadedPath);
        }
    }
}
