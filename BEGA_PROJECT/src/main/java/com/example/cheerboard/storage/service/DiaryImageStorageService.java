package com.example.cheerboard.storage.service;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageObjectKey;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.cheerboard.storage.validator.ImageValidator;
import com.example.common.exception.BadRequestBusinessException;
import com.example.media.entity.MediaDomain;
import com.example.media.service.MediaObjectKeyGuard;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;
import reactor.core.publisher.Mono;

/**
 * 직관일지(Diary) 및 시야뷰(SeatView) 이미지 업로드·삭제·Signed URL·다운로드 전담 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DiaryImageStorageService {

    private final StorageStrategy storageStrategy;
    private final ImageValidator validator;
    private final StorageConfig config;
    private final com.example.common.image.ImageUtil imageUtil;
    private final com.example.common.image.ImageOptimizationMetricsService metricsService;
    private final MediaObjectKeyGuard mediaObjectKeyGuard;
    private final com.example.media.service.DiaryDirectMediaUploadService diaryDirectMediaUploadService;

    @Transactional
    public Mono<List<String>> uploadDiaryImages(Long userId, Long diaryId, List<MultipartFile> files, ExecutorService imageUploadExecutor) {
        log.info("다이어리 이미지 업로드 시작 (Optimized): userId={}, diaryId={}, 파일 수={}",
                userId, diaryId, files != null ? files.size() : 0);
        metricsService.recordRequest("diary");
        metricsService.recordLegacyEndpoint("diary_images");

        if (files == null || files.isEmpty()) {
            return Mono.just(List.of());
        }

        if (files.size() > config.getMaxImagesPerDiary()) {
            metricsService.recordReject("diary", "too_many_files");
            return Mono.error(new IllegalArgumentException(
                    String.format("이미지는 최대 %d개까지 업로드할 수 있습니다.",
                            config.getMaxImagesPerDiary())));
        }

        try {
            for (MultipartFile file : files) {
                validator.validateFile(file);
            }
        } catch (IllegalArgumentException e) {
            metricsService.recordReject("diary", "invalid_diary_image");
            return Mono.error(e);
        }

        // 1. Process and Upload in Parallel using CompletableFuture (matching
        // uploadPostImages style for consistency)
        return Mono.fromCallable(() -> {
            List<CompletableFuture<String>> futures = files.stream()
                    .map(file -> CompletableFuture.supplyAsync(() -> {
                        try {
                            // 이미지 압축 및 WebP 변환
                            var processed = imageUtil.process(file, "diary");

                            Objects.requireNonNull(diaryId, "diaryId");
                            return diaryDirectMediaUploadService.upload(Objects.requireNonNull(userId), processed);
                        } catch (Exception e) {
                            throw new RuntimeException("다이어리 이미지 업로드 실패: " + file.getOriginalFilename(), e);
                        }
                    }, imageUploadExecutor))
                    .toList();

            try {
                CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
                return futures.stream()
                        .map(CompletableFuture::join)
                        .filter(Objects::nonNull)
                        .toList();
            } catch (Exception e) {
                log.error("다이어리 병렬 업로드 중 오류 발생", e);
                throw new RuntimeException("이미지 업로드 중 오류가 발생했습니다.", e);
            }
        });
    }

    @Transactional
    Mono<Void> deleteDiaryImagesUnchecked(List<String> storagePaths) {
        return deleteDiaryImages(storagePaths, null, null);
    }

    @Deprecated(forRemoval = false)
    public Mono<Void> deleteDiaryImages(List<String> storagePaths) {
        return deleteDiaryImagesUnchecked(storagePaths);
    }

    @Transactional
    public Mono<Void> deleteDiaryImages(List<String> storagePaths, Long ownerUserId, Long diaryId) {
        log.info("다이어리 이미지 삭제 시작: 총 {}개", storagePaths != null ? storagePaths.size() : 0);

        // 빈 리스트 체크
        if (storagePaths == null || storagePaths.isEmpty()) {
            log.debug("삭제할 파일이 없습니다.");
            return Mono.empty();
        }

        boolean hasUnverifiedObject = storagePaths.stream().filter(StringUtils::hasText)
                .anyMatch(path -> !StringUtils.hasText(config.getDiaryBucket()) || isHttpUrl(path.strip())
                        || !StringUtils.hasText(normalizeDiaryStoragePath(path)));
        boolean hasLegacyObject = storagePaths.stream()
                .filter(path -> !mayBeManagedDiaryObject(path))
                .map(this::normalizeDiaryStoragePath)
                .filter(StringUtils::hasText)
                .filter(path -> !isHttpUrl(path))
                // Normalization can itself change which physical key the storage strategy addresses.
                .filter(path -> !mayBeManagedDiaryObject(path))
                // Managed assets are reclaimed only after their links and seat-view references are rechecked.
                .filter(path -> !MediaDomain.DIARY.isManagedPath(path))
                .findAny().isPresent();
        if (hasLegacyObject || hasUnverifiedObject) {
            return Mono.error(new com.example.common.exception.ConflictBusinessException(
                    "LEGACY_DIARY_MEDIA_DELETE_UNAVAILABLE", "확인이 필요한 이미지가 있어 현재 직관일지를 삭제할 수 없습니다."));
        }
        return Mono.empty();
    }

    private boolean mayBeManagedDiaryObject(String pathOrUrl) {
        if (!StringUtils.hasText(pathOrUrl) || isHttpUrl(pathOrUrl.strip())) return true;
        String bucket = config.getDiaryBucket();
        if (!StringUtils.hasText(bucket)) return true;
        return StorageObjectKey.isWithinResolvedPrefix(bucket, pathOrUrl, "media/diary/");
    }

    /** Only unambiguous storage keys can establish that a photo reference is unchanged. */
    public boolean sameDiaryStorageObject(String first, String second) {
        String bucket = config.getDiaryBucket();
        if (!StringUtils.hasText(bucket) || !StringUtils.hasText(first) || !StringUtils.hasText(second)) return false;
        try {
            return com.example.cheerboard.storage.strategy.StorageObjectIdentity.of(bucket, bucket, first)
                    .equals(com.example.cheerboard.storage.strategy.StorageObjectIdentity.of(bucket, bucket, second));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /**
     * 다이어리 이미지 Signed URL 생성 (0개, 1개, 여러 개 모두 처리)
     */
    Mono<List<String>> getDiaryImageSignedUrlsUnchecked(List<String> storagePaths) {
        return getDiaryImageSignedUrls(storagePaths, null, null);
    }

    @Deprecated(forRemoval = false)
    public Mono<List<String>> getDiaryImageSignedUrls(List<String> storagePaths) {
        return getDiaryImageSignedUrlsUnchecked(storagePaths);
    }

    public Mono<List<String>> getDiaryImageSignedUrls(List<String> storagePaths, Long ownerUserId, Long diaryId) {
        return getDiaryImageSignedUrls(storagePaths, ownerUserId, diaryId, config.getSignedUrlTtlSeconds());
    }

    public Mono<List<String>> getDiaryImageSignedUrls(
            List<String> storagePaths,
            Long ownerUserId,
            Long diaryId,
            int expiresInSeconds) {
        log.debug("다이어리 이미지 URL 생성 시작: 총 {}개", storagePaths != null ? storagePaths.size() : 0);

        // 빈 리스트 체크
        if (storagePaths == null || storagePaths.isEmpty()) {
            log.debug("URL 생성할 파일이 없습니다.");
            return Mono.just(List.of());
        }

        List<Mono<String>> urlMonos = storagePaths.stream()
                .map(path -> resolveDiarySignedUrl(path, ownerUserId, diaryId, expiresInSeconds))
                .toList();

        return Mono.zip(urlMonos, results -> {
            List<String> urls = new ArrayList<>();
            for (Object result : results) {
                if (result != null && !result.toString().isEmpty()) {
                    urls.add((String) result);
                }
            }
            log.info("다이어리 이미지 URL 생성 완료: 총 {}개", urls.size());
            return urls;
        });
    }

    public Mono<List<String>> getSeatViewImageSignedUrls(
            List<String> storagePaths,
            Long ownerUserId,
            Long seatViewId) {
        return getSeatViewImageSignedUrls(
                storagePaths, ownerUserId, seatViewId, config.getSignedUrlTtlSeconds());
    }

    public Mono<List<String>> getSeatViewImageSignedUrls(
            List<String> storagePaths,
            Long ownerUserId,
            Long seatViewId,
            int expiresInSeconds) {
        if (storagePaths == null || storagePaths.isEmpty()) {
            return Mono.just(List.of());
        }
        List<Mono<String>> urlMonos = storagePaths.stream()
                .map(path -> {
                    if (!mediaObjectKeyGuard.canReadSeatViewKey(path, ownerUserId, seatViewId)) {
                        return Mono.<String>empty();
                    }
                    return storageStrategy.getUrl(
                                    Objects.requireNonNull(config.getDiaryBucket()),
                                    path,
                                    expiresInSeconds)
                            .doOnError(err -> log.error("시야뷰 이미지 URL 생성 실패: path={}, error={}", path, err.getMessage()))
                            .onErrorResume(err -> Mono.empty());
                })
                .toList();
        return Mono.zip(urlMonos, results -> {
            List<String> urls = new ArrayList<>();
            for (Object result : results) {
                if (result != null && !result.toString().isEmpty()) {
                    urls.add((String) result);
                }
            }
            return urls;
        });
    }

    public List<String> normalizeDiaryStoragePaths(List<String> storagePaths) {
        if (storagePaths == null || storagePaths.isEmpty()) {
            return List.of();
        }

        return storagePaths.stream()
                .map(this::normalizeDiaryStoragePath)
                .filter(StringUtils::hasText)
                .toList();
    }

    public List<String> normalizeDiaryStoragePathsForWrite(
            List<String> storagePaths,
            Long ownerUserId,
            Long diaryId,
            boolean allowLegacy) {
        List<String> normalizedPaths = normalizeDiaryStoragePaths(storagePaths);
        for (String path : normalizedPaths) {
            mediaObjectKeyGuard.requireDiaryWriteKey(path, ownerUserId, diaryId, allowLegacy);
        }
        return normalizedPaths;
    }

    public String normalizeDiaryStoragePath(String pathOrUrl) {
        if (!StringUtils.hasText(pathOrUrl)) {
            return null;
        }

        String normalized = pathOrUrl.strip();
        if (isHttpUrl(normalized)) {
            String extracted = extractDiaryStoragePathFromUrl(normalized);
            if (StringUtils.hasText(extracted)) {
                normalized = extracted;
            } else {
                return normalized;
            }
        }

        normalized = stripBucketPrefix(normalized, config.getDiaryBucket());
        if (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    private Mono<String> resolveDiarySignedUrl(
            String pathOrUrl,
            Long ownerUserId,
            Long diaryId,
            int expiresInSeconds) {
        if (!StringUtils.hasText(pathOrUrl)) {
            return Mono.empty();
        }

        String normalizedPath = normalizeDiaryStoragePath(pathOrUrl);
        if (!StringUtils.hasText(normalizedPath)) {
            return Mono.empty();
        }
        if (isHttpUrl(normalizedPath)) {
            return expiresInSeconds == config.getSignedUrlTtlSeconds()
                    ? Mono.just(normalizedPath)
                    : Mono.empty();
        }
        if (!canReadDiaryKey(normalizedPath, ownerUserId, diaryId)) {
            log.warn("다이어리 이미지 URL 생성 건너뜀: owner mismatch path={}", normalizedPath);
            return Mono.empty();
        }

        return storageStrategy
                .getUrl(Objects.requireNonNull(config.getDiaryBucket()), normalizedPath, expiresInSeconds)
                .doOnError(err -> log.error("다이어리 이미지 URL 생성 실패: path={}, error={}",
                        normalizedPath, err.getMessage()))
                .onErrorResume(err -> Mono.empty());
    }

    private String extractDiaryStoragePathFromUrl(String url) {
        if (!StringUtils.hasText(url)) {
            return null;
        }

        int managedIndex = url.indexOf("/media/diary/");
        if (managedIndex != -1) {
            return url.substring(managedIndex + 1).split("\\?")[0];
        }

        int legacyIndex = url.indexOf("/diary/");
        if (legacyIndex != -1) {
            return url.substring(legacyIndex + 1).split("\\?")[0];
        }

        String bucket = config.getDiaryBucket();
        if (StringUtils.hasText(bucket) && url.contains("/" + bucket + "/")) {
            String[] parts = url.split("/" + bucket + "/");
            if (parts.length >= 2) {
                return parts[parts.length - 1].split("\\?")[0];
            }
        }
        return null;
    }

    private String stripBucketPrefix(String storagePath, String bucket) {
        if (!StringUtils.hasText(storagePath) || !StringUtils.hasText(bucket)) {
            return storagePath;
        }

        String bucketPrefix = bucket + "/";
        if (storagePath.startsWith(bucketPrefix)) {
            return storagePath.substring(bucketPrefix.length());
        }
        return storagePath;
    }

    private boolean isHttpUrl(String value) {
        return value.startsWith("http://") || value.startsWith("https://");
    }

    private boolean canReadDiaryKey(String normalizedPath, Long ownerUserId, Long diaryId) {
        if (ownerUserId == null && diaryId == null) {
            return true;
        }
        return mediaObjectKeyGuard.canReadDiaryKey(normalizedPath, ownerUserId, diaryId);
    }

    private byte[] downloadDiaryImageBytesUnchecked(String pathOrUrl) {
        String normalizedPath = normalizeDiaryStoragePath(pathOrUrl);
        if (!StringUtils.hasText(normalizedPath) || isHttpUrl(normalizedPath)) {
            throw new IllegalArgumentException("다운로드할 다이어리 이미지 경로가 올바르지 않습니다.");
        }

        var storedObject = storageStrategy.download(config.getDiaryBucket(), normalizedPath).block();
        if (storedObject == null || storedObject.bytes() == null || storedObject.bytes().length == 0) {
            throw new IllegalArgumentException("다이어리 이미지를 읽을 수 없습니다.");
        }
        return storedObject.bytes();
    }

    @Deprecated(forRemoval = false)
    public byte[] downloadDiaryImageBytes(String pathOrUrl) {
        return downloadDiaryImageBytesUnchecked(pathOrUrl);
    }

    public byte[] downloadDiaryImageBytesForUser(String pathOrUrl, Long ownerUserId, Long diaryId) {
        String normalizedPath = normalizeDiaryStoragePath(pathOrUrl);
        if (!StringUtils.hasText(normalizedPath) || isHttpUrl(normalizedPath)
                || !mediaObjectKeyGuard.canReadDiaryKey(normalizedPath, ownerUserId, diaryId)) {
            throw new BadRequestBusinessException("MEDIA_ASSET_NOT_FOUND", "업로드를 다시 완료한 뒤 저장해주세요.");
        }

        return downloadDiaryImageBytesUnchecked(normalizedPath);
    }

}
