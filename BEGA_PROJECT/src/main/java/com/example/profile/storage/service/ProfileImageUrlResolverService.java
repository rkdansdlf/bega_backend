package com.example.profile.storage.service;

import static com.example.common.config.CacheConfig.SIGNED_URLS;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.media.service.MediaObjectKeyGuard;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;

/**
 * 프로필 이미지 Signed URL 해석·캐싱 및 피드 아바타 URL 변환 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProfileImageUrlResolverService {

    private static final Pattern KAKAO_PROFILE_SIZE_PATTERN =
            Pattern.compile("_(?:\\d{2,4})x(?:\\d{2,4})(?=\\.[a-zA-Z0-9]+(?:\\?|#|$))");
    private static final String KAKAO_HIGH_RES_SUFFIX = "_640x640";
    private static final Pattern GOOGLE_PROFILE_SIZE_PATTERN =
            Pattern.compile("=s\\d+(?:-c)?(?=\\.[a-zA-Z0-9]+(?:\\?|$))");
    private static final Pattern GOOGLE_PROFILE_QUERY_SIZE_PATTERN = Pattern.compile("([?&])sz=\\d+");
    private static final Pattern NAVER_PROFILE_SIZE_PATTERN =
            Pattern.compile("_(?:\\d{2,4})x(?:\\d{2,4})(?=\\.[a-zA-Z0-9]+(?:\\?|#|$))");
    private static final String GOOGLE_HIGH_RES_SIZE = "640";
    private static final String PROFILE_SIZE_SUFFIX = "640x640";
    private static final String LEGACY_FEED_SEGMENT = "feed";
    private static final String FEED_V2_SEGMENT = "feed-v2";
    private static final String FEED_V3_SEGMENT = "feed-v3";
    private static final String SIGNED_URL_CACHE_KEY_PREFIX = "profile:";

    private final StorageStrategy storageStrategy;
    private final StorageConfig config;
    private final CacheManager cacheManager;
    private final MediaObjectKeyGuard mediaObjectKeyGuard;
    private final ProfileImagePathService profileImagePathService;

    String getProfileImageUrlUnchecked(String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isEmpty()) {
            return null;
        }

        String normalizedPathOrUrl = normalizeRemoteProfileImageUrl(pathOrUrl);

        // 1. 이미 http로 시작하는 URL인 경우 (외부 이미지 또는 Legacy 데이터)
        if (profileImagePathService.isHttpUrl(normalizedPathOrUrl)) {
            // 만약 우리 버킷의 Signed URL이라면, Path를 추출하여 재서명 시도 (Auto-healing)
            String extracted = profileImagePathService.extractStoragePathFromUrl(normalizedPathOrUrl);
            if (extracted != null) {
                String resolvedUrl = resolveProfilePathToUrl(extracted);
                if (resolvedUrl != null) {
                    return resolvedUrl;
                }
                // 재서명 실패 시 원본 URL을 그대로 사용 (dev/local 환경 호환)
                return normalizedPathOrUrl;
            }
            return normalizedPathOrUrl;
        }

        // 2. 경로(Path)인 경우 -> Signed URL 생성
        return resolveProfilePathToUrl(normalizedPathOrUrl);
    }

    public String getProfileImageUrlForUser(Long ownerUserId, String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isEmpty()) {
            return null;
        }

        String normalizedPathOrUrl = normalizeRemoteProfileImageUrl(pathOrUrl);
        if (profileImagePathService.isHttpUrl(normalizedPathOrUrl)) {
            String extracted = profileImagePathService.extractStoragePathFromUrl(normalizedPathOrUrl);
            if (extracted != null) {
                return resolveProfilePathToUrlForUser(extracted, ownerUserId, true);
            }
            return normalizedPathOrUrl;
        }

        return resolveProfilePathToUrlForUser(normalizedPathOrUrl, ownerUserId, true);
    }

    String getProfileImageUrlForCheerFeedUnchecked(String pathOrUrl) {
        return getProfileImageUrlForCheerFeedUnchecked(pathOrUrl, null);
    }

    String getProfileImageUrlForCheerFeedUnchecked(String pathOrUrl, String profileFeedImageUrl) {
        if (isTrustedFeedImagePath(profileFeedImageUrl)) {
            String resolvedFeedUrl = getProfileImageUrlUnchecked(profileFeedImageUrl);
            if (resolvedFeedUrl != null && !resolvedFeedUrl.isBlank()) {
                return resolvedFeedUrl;
            }
        }

        String resolvedCandidateFeedPath = resolveProfileFeedCandidatePath(pathOrUrl);
        if (resolvedCandidateFeedPath != null) {
            String resolvedFeedUrl = generateProfileImageUrl(resolvedCandidateFeedPath);
            if (resolvedFeedUrl != null && !resolvedFeedUrl.isBlank()) {
                return resolvedFeedUrl;
            }
        }

        return getProfileImageUrlUnchecked(pathOrUrl);
    }

    public String getProfileImageUrlForCheerFeed(Long ownerUserId, String pathOrUrl, String profileFeedImageUrl) {
        if (isTrustedFeedImagePath(profileFeedImageUrl)
                && mediaObjectKeyGuard.canReadProfileKey(profileFeedImageUrl, ownerUserId, true)) {
            String resolvedFeedUrl = getProfileImageUrlForUser(ownerUserId, profileFeedImageUrl);
            if (resolvedFeedUrl != null && !resolvedFeedUrl.isBlank()) {
                return resolvedFeedUrl;
            }
        }

        String resolvedCandidateFeedPath = resolveProfileFeedCandidatePath(pathOrUrl);
        if (resolvedCandidateFeedPath != null
                && mediaObjectKeyGuard.canReadProfileKey(resolvedCandidateFeedPath, ownerUserId, true)) {
            String resolvedFeedUrl = generateProfileImageUrl(resolvedCandidateFeedPath);
            if (resolvedFeedUrl != null && !resolvedFeedUrl.isBlank()) {
                return resolvedFeedUrl;
            }
        }

        return getProfileImageUrlForUser(ownerUserId, pathOrUrl);
    }

    private String resolveProfileFeedCandidatePath(String pathOrUrl) {
        String normalizedPath = profileImagePathService.extractNormalizedStoragePath(pathOrUrl);
        if (normalizedPath == null || normalizedPath.isBlank()) {
            return null;
        }

        if (normalizedPath.startsWith(ProfileImagePathService.MEDIA_PROFILE_FEED_PREFIX)) {
            return normalizedPath;
        }

        if (normalizedPath.startsWith(ProfileImagePathService.MEDIA_PROFILE_PREFIX)) {
            String relativePath = normalizedPath.substring(ProfileImagePathService.MEDIA_PROFILE_PREFIX.length());
            String[] segments = relativePath.split("/");
            if (segments.length < 2) {
                return null;
            }
            return ProfileImagePathService.MEDIA_PROFILE_FEED_PREFIX + segments[0] + "/" + segments[1];
        }

        if (!normalizedPath.startsWith("profiles/")) {
            return null;
        }

        String[] segments = normalizedPath.split("/");
        if (segments.length < 3) {
            return null;
        }
        if (segments.length >= 4
                && (LEGACY_FEED_SEGMENT.equals(segments[2])
                || FEED_V2_SEGMENT.equals(segments[2])
                || FEED_V3_SEGMENT.equals(segments[2]))) {
            return null;
        }

        String userId = segments[1];
        String fileName = segments[segments.length - 1];
        if (userId == null || userId.isBlank() || fileName == null || fileName.isBlank()) {
            return null;
        }

        String feedV3CandidatePath = "profiles/" + userId + "/" + FEED_V3_SEGMENT + "/" + fileName;
        if (hasProfileStoragePath(feedV3CandidatePath)) {
            return feedV3CandidatePath;
        }

        String feedV2CandidatePath = "profiles/" + userId + "/" + FEED_V2_SEGMENT + "/" + fileName;
        if (hasProfileStoragePath(feedV2CandidatePath)) {
            return feedV2CandidatePath;
        }

        return null;
    }

    private boolean isTrustedFeedImagePath(String pathOrUrl) {
        String normalizedPath = profileImagePathService.extractNormalizedStoragePath(pathOrUrl);
        if (normalizedPath == null || normalizedPath.isBlank()) {
            return false;
        }

        String[] segments = normalizedPath.split("/");
        return segments.length >= 4
                && (("profiles".equals(segments[0])
                && (FEED_V3_SEGMENT.equals(segments[2]) || FEED_V2_SEGMENT.equals(segments[2])))
                || ("media".equals(segments[0]) && "profile-feed".equals(segments[1])));
    }

    private boolean hasProfileStoragePath(String storagePath) {
        if (storagePath == null || storagePath.isBlank()) {
            return false;
        }
        if (config.getProfileBucket() == null || config.getProfileBucket().isBlank()) {
            return false;
        }

        try {
            Boolean exists = storageStrategy.exists(config.getProfileBucket(), storagePath).block();
            return exists != null && exists;
        } catch (Exception e) {
            log.warn("프로필 썸네일 존재 여부 확인 실패: path={}, error={}", storagePath, e.getMessage());
            return false;
        }
    }

    private String resolveProfilePathToUrl(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }

        String normalizedPath = profileImagePathService.normalizeStoragePath(rawPath);
        String resolved = generateProfileImageUrl(normalizedPath);
        if (resolved != null) {
            return resolved;
        }

        if (!normalizedPath.equals(rawPath)) {
            return generateProfileImageUrl(rawPath);
        }

        return null;
    }

    private String resolveProfilePathToUrlForUser(String rawPath, Long ownerUserId, boolean allowFeedPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }

        String normalizedPath = profileImagePathService.normalizeStoragePath(rawPath);
        if (normalizedPath.startsWith("/")) {
            normalizedPath = normalizedPath.substring(1);
        }
        if (!profileImagePathService.isInternalProfileStorageReference(normalizedPath)
                || !mediaObjectKeyGuard.canReadProfileKey(normalizedPath, ownerUserId, allowFeedPath)) {
            log.warn("프로필 이미지 URL 생성 건너뜀: owner mismatch path={}", normalizedPath);
            return null;
        }

        return generateProfileImageUrl(normalizedPath);
    }

    private String generateProfileImageUrl(String storagePath) {
        if (storagePath == null || storagePath.isBlank()) {
            return null;
        }

        Cache cache = cacheManager.getCache(SIGNED_URLS);
        String cacheKey = SIGNED_URL_CACHE_KEY_PREFIX + storagePath;
        if (cache != null) {
            String cached = getCachedSignedUrl(cache, cacheKey);
            if (cached != null && !cached.isBlank()) {
                return cached;
            }
        }

        try {
            String url = storageStrategy.getUrl(config.getProfileBucket(), storagePath, config.getSignedUrlTtlSeconds())
                    .block();
            if (url == null || url.isBlank()) {
                return null;
            }
            if (cache != null) {
                cacheSignedUrl(cache, cacheKey, url);
            }
            return url;
        } catch (Exception e) {
            log.warn("프로필 이미지 URL 생성 실패: path={}, error={}", storagePath, e.getMessage());
            return null;
        }
    }

    private String getCachedSignedUrl(Cache cache, String cacheKey) {
        try {
            return cache.get(cacheKey, String.class);
        } catch (RuntimeException e) {
            log.warn("프로필 Signed URL 캐시 조회 실패. 캐시 엔트리를 비우고 재생성합니다: key={}", cacheKey, e);
            safeEvictCacheEntry(cache, cacheKey);
            return null;
        }
    }

    private void cacheSignedUrl(Cache cache, String cacheKey, String url) {
        try {
            cache.put(cacheKey, url);
        } catch (RuntimeException e) {
            log.warn("프로필 Signed URL 캐시 저장 실패. 응답은 계속 진행합니다: key={}", cacheKey, e);
            safeEvictCacheEntry(cache, cacheKey);
        }
    }

    private void safeEvictCacheEntry(Cache cache, Object key) {
        if (cache == null || key == null) {
            return;
        }
        try {
            cache.evict(key);
        } catch (RuntimeException e) {
            log.warn("프로필 Signed URL 캐시 무효화 실패: key={}", key, e);
        }
    }

    // 외부 소셜 프로필 URL은 도메인 특성상 썸네일 크기 토큰이 고정되어 내려오는 경우가 있어
    // cheer 피드에서 크기 품질 저하를 줄이기 위해 표시 크기에 맞게 상향 해석합니다.
    private String normalizeRemoteProfileImageUrl(String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isBlank()) {
            return pathOrUrl;
        }

        String lowered = pathOrUrl.toLowerCase();

        if (lowered.contains("kakaocdn.net")) {
            return KAKAO_PROFILE_SIZE_PATTERN.matcher(pathOrUrl).replaceAll(KAKAO_HIGH_RES_SUFFIX);
        }

        if (lowered.contains("googleusercontent.com")) {
            String withFixedPathSize = GOOGLE_PROFILE_SIZE_PATTERN.matcher(pathOrUrl)
                    .replaceAll("=" + GOOGLE_HIGH_RES_SIZE + "-c");
            String withQuerySize = GOOGLE_PROFILE_QUERY_SIZE_PATTERN.matcher(withFixedPathSize)
                    .replaceAll("$1sz=" + GOOGLE_HIGH_RES_SIZE);
            if (withQuerySize.contains("googleusercontent.com")
                    && !GOOGLE_PROFILE_QUERY_SIZE_PATTERN.matcher(withQuerySize).find()) {
                String separator = withQuerySize.contains("?") ? "&" : "?";
                return withQuerySize + separator + "sz=" + GOOGLE_HIGH_RES_SIZE;
            }
            return withQuerySize;
        }

        if (lowered.contains("naver") || lowered.contains("phinf") || lowered.contains("dthumb")) {
            return NAVER_PROFILE_SIZE_PATTERN.matcher(pathOrUrl).replaceAll("_" + PROFILE_SIZE_SUFFIX);
        }

        return pathOrUrl;
    }
}
