package com.example.profile.storage.service;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.media.service.MediaObjectKeyGuard;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 프로필 이미지 스토리지 경로 정규화 및 레거시 정리 키 수집 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProfileImagePathService {

    static final String MEDIA_PROFILE_PREFIX = "media/profile/";
    static final String MEDIA_PROFILE_FEED_PREFIX = "media/profile-feed/";

    private final StorageConfig config;
    private final MediaObjectKeyGuard mediaObjectKeyGuard;

    public String normalizeProfileStoragePath(String pathOrUrl) {
        if (!StringUtils.hasText(pathOrUrl)) {
            return pathOrUrl;
        }

        String normalizedPath = extractNormalizedStoragePath(pathOrUrl);
        if (StringUtils.hasText(normalizedPath)) {
            return normalizedPath;
        }

        return pathOrUrl.strip();
    }

    public String normalizeProfileStoragePathForUser(Long userId, String pathOrUrl) {
        String normalizedPath = normalizeProfileStoragePath(pathOrUrl);
        if (!StringUtils.hasText(normalizedPath)) {
            return normalizedPath;
        }

        mediaObjectKeyGuard.requireProfileWriteKey(normalizedPath, userId);

        return normalizedPath;
    }

    List<String> collectLegacyProfileCleanupKeys(
            Long ownerUserId,
            String oldProfilePath,
            String oldFeedPath,
            String newProfilePath,
            String newFeedPath) {
        Set<String> cleanupKeys = new LinkedHashSet<>();
        collectLegacyProfileCleanupKey(ownerUserId, oldProfilePath, newProfilePath, newFeedPath, cleanupKeys);
        collectLegacyProfileCleanupKey(ownerUserId, oldFeedPath, newProfilePath, newFeedPath, cleanupKeys);
        return List.copyOf(cleanupKeys);
    }

    String extractNormalizedStoragePath(String pathOrUrl) {
        if (pathOrUrl == null || pathOrUrl.isBlank()) {
            return null;
        }

        String normalizedPath = isHttpUrl(pathOrUrl) ? extractStoragePathFromUrl(pathOrUrl) : pathOrUrl;
        if (normalizedPath == null || normalizedPath.isBlank()) {
            return null;
        }

        normalizedPath = normalizeStoragePath(normalizedPath).strip();
        if (normalizedPath.startsWith("/")) {
            normalizedPath = normalizedPath.substring(1);
        }
        return normalizedPath;
    }

    String normalizeStoragePath(String storagePath) {
        if (storagePath == null || storagePath.isBlank()) {
            return storagePath;
        }

        String bucket = config.getProfileBucket();
        if (bucket == null || bucket.isBlank()) {
            return storagePath;
        }

        String bucketPrefix = bucket + "/";
        if (storagePath.startsWith(bucketPrefix)) {
            return storagePath.substring(bucketPrefix.length());
        }

        return storagePath;
    }

    boolean isHttpUrl(String value) {
        return value.startsWith("http://") || value.startsWith("https://");
    }

    boolean isInternalProfileStorageReference(String path) {
        if (!StringUtils.hasText(path)) {
            return false;
        }
        String normalized = path.strip();
        return normalized.startsWith(MEDIA_PROFILE_PREFIX)
                || normalized.startsWith(MEDIA_PROFILE_FEED_PREFIX)
                || normalized.startsWith("profiles/")
                || normalized.contains("/" + MEDIA_PROFILE_PREFIX)
                || normalized.contains("/" + MEDIA_PROFILE_FEED_PREFIX)
                || normalized.contains("/profiles/");
    }

    String extractStoragePathFromUrl(String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }

        try {
            // 1. "profiles/" 경로 패턴을 먼저 찾음 (Bucket 이름 무관하게 동작)
            int mediaProfileFeedIndex = url.indexOf("/media/profile-feed/");
            if (mediaProfileFeedIndex != -1) {
                String pathWithQuery = url.substring(mediaProfileFeedIndex + 1);
                return pathWithQuery.split("\\?")[0];
            }

            int mediaProfileIndex = url.indexOf("/media/profile/");
            if (mediaProfileIndex != -1) {
                String pathWithQuery = url.substring(mediaProfileIndex + 1);
                return pathWithQuery.split("\\?")[0];
            }

            int profilesIndex = url.indexOf("/profiles/");
            if (profilesIndex != -1) {
                String pathWithQuery = url.substring(profilesIndex + 1);
                return pathWithQuery.split("\\?")[0];
            }

            // 2. Bucket 이름 기반 파싱 (Legacy logic backup)
            String bucketName = config.getProfileBucket();
            if (bucketName != null && !bucketName.isEmpty() && url.contains("/" + bucketName + "/")) {
                String[] parts = url.split("/" + bucketName + "/");
                if (parts.length >= 2) {
                    return parts[parts.length - 1].split("\\?")[0];
                }
            }
        } catch (Exception e) {
            log.warn("URL 파싱 실패: {}", url);
        }
        return null;
    }

    private void collectLegacyProfileCleanupKey(
            Long ownerUserId,
            String oldPathOrUrl,
            String newProfilePath,
            String newFeedPath,
            Set<String> cleanupKeys) {
        if (!StringUtils.hasText(oldPathOrUrl)) {
            return;
        }
        String storagePath = legacyProfileStoragePathForCleanup(oldPathOrUrl);
        String ownedLegacyPrefix = "profiles/" + ownerUserId + "/";
        if (!StringUtils.hasText(storagePath)
                || !storagePath.startsWith(ownedLegacyPrefix)
                || storagePath.equals(newProfilePath)
                || storagePath.equals(newFeedPath)) {
            return;
        }
        if (mediaObjectKeyGuard.canReadProfileKey(storagePath, ownerUserId, true)) {
            cleanupKeys.add(storagePath);
        }
    }

    private String legacyProfileStoragePathForCleanup(String pathOrUrl) {
        String candidate = pathOrUrl.strip();
        if (!isHttpUrl(candidate)) {
            return normalizeProfileStoragePath(candidate);
        }
        try {
            URI uri = URI.create(candidate);
            if (!usesConfiguredStorageOrigin(uri)) {
                return null;
            }
            String extracted = extractStoragePathFromUrl(uri.getRawPath());
            return StringUtils.hasText(extracted) ? normalizeProfileStoragePath(extracted) : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private boolean usesConfiguredStorageOrigin(URI candidate) {
        String configuredEndpoint = config.getS3Endpoint();
        if (!StringUtils.hasText(configuredEndpoint)) {
            return false;
        }
        try {
            URI endpoint = URI.create(configuredEndpoint.strip());
            return candidate.getUserInfo() == null
                    && endpoint.getUserInfo() == null
                    && candidate.getScheme() != null
                    && candidate.getScheme().equalsIgnoreCase(endpoint.getScheme())
                    && candidate.getHost() != null
                    && endpoint.getHost() != null
                    && candidate.getHost().equalsIgnoreCase(endpoint.getHost())
                    && effectivePort(candidate) == effectivePort(endpoint);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        if ("https".equalsIgnoreCase(uri.getScheme())) {
            return 443;
        }
        if ("http".equalsIgnoreCase(uri.getScheme())) {
            return 80;
        }
        return -1;
    }
}
