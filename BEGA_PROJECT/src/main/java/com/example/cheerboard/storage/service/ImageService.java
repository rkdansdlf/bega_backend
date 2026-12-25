package com.example.cheerboard.storage.service;

import jakarta.persistence.EntityNotFoundException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import static com.example.common.config.CacheConfig.POST_IMAGE_URLS;

import org.springframework.cache.CacheManager;

import com.example.cheerboard.config.CurrentUser;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.service.PermissionValidator;
import com.example.cheerboard.storage.dto.PostImageDto;
import com.example.cheerboard.storage.dto.SignedUrlDto;
import com.example.cheerboard.storage.entity.PostImage;
import com.example.cheerboard.storage.repository.PostImageRepository;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.cheerboard.storage.strategy.StorageObjectKey;
import com.example.cheerboard.storage.validator.ImageValidator;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.auth.entity.UserEntity;
import com.example.auth.service.PublicVisibilityVerifier;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.InternalServerBusinessException;
import com.example.common.exception.NotFoundBusinessException;
import com.example.media.service.MediaObjectKeyGuard;
import com.example.media.service.CheerIndividualMediaDeletion;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetLink;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.entity.MediaLinkRole;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * 이미지 업로드/삭제/조회 서비스
 * - 보상 트랜잭션: 스토리지 업로드 성공 -> DB 실패 시 스토리지 롤백
 * - 썸네일 단일성: 게시글당 1개만 허용
 */
@Service
@Slf4j
public class ImageService {

    private record UploadResult(String path, com.example.common.image.ImageUtil.ProcessedImage info) {
    }

    private static final int DEFAULT_IMAGE_UPLOAD_THREADS =
            Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
    private static final int DEFAULT_IMAGE_UPLOAD_QUEUE_CAPACITY = 64;
    private static final AtomicInteger IMAGE_UPLOAD_THREAD_SEQUENCE = new AtomicInteger();

    private final PostImageRepository postImageRepo;
    private final CheerPostRepo postRepo;
    private final StorageStrategy storageStrategy; // OCI Object Storage Strategy
    private final ImageValidator validator;
    private final StorageConfig config;
    private final CurrentUser currentUser;
    // 리팩토링된 컴포넌트들
    private final PermissionValidator permissionValidator;
    private final com.example.common.image.ImageUtil imageUtil;
    private final com.example.common.image.ImageOptimizationMetricsService metricsService;
    private final PublicVisibilityVerifier publicVisibilityVerifier;
    private final MediaObjectKeyGuard mediaObjectKeyGuard;
    private final CheerIndividualMediaDeletion individualMediaDeletion;
    private final PlatformTransactionManager transactionManager;
    private final MediaAssetRepository mediaAssetRepository;
    private final MediaAssetLinkRepository mediaAssetLinkRepository;
    private final CheerPostPurgeReferenceGuard purgeReferenceGuard;
    private final PostImageUrlCacheService postImageUrlCacheService;
    private final DiaryImageStorageService diaryImageStorageService;
    private volatile ExecutorService imageUploadExecutor;
    private volatile MeterRegistry imageUploadMeterRegistry = Metrics.globalRegistry;
    private volatile boolean imageUploadExecutorMetricsRegistered;

    public ImageService(
            PostImageRepository postImageRepo,
            CheerPostRepo postRepo,
            StorageStrategy storageStrategy,
            ImageValidator validator,
            StorageConfig config,
            CurrentUser currentUser,
            PermissionValidator permissionValidator,
            CacheManager cacheManager,
            StringRedisTemplate stringRedisTemplate,
            com.example.common.image.ImageUtil imageUtil,
            com.example.common.image.ImageOptimizationMetricsService metricsService,
            PublicVisibilityVerifier publicVisibilityVerifier,
            MediaObjectKeyGuard mediaObjectKeyGuard,
            CheerIndividualMediaDeletion individualMediaDeletion,
            PlatformTransactionManager transactionManager,
            MediaAssetRepository mediaAssetRepository,
            MediaAssetLinkRepository mediaAssetLinkRepository,
            CheerPostPurgeReferenceGuard purgeReferenceGuard,
            com.example.media.service.DiaryDirectMediaUploadService diaryDirectMediaUploadService) {
        this(
                postImageRepo,
                postRepo,
                storageStrategy,
                validator,
                config,
                currentUser,
                permissionValidator,
                cacheManager,
                stringRedisTemplate,
                imageUtil,
                metricsService,
                publicVisibilityVerifier,
                mediaObjectKeyGuard,
                individualMediaDeletion,
                transactionManager,
                mediaAssetRepository,
                mediaAssetLinkRepository,
                purgeReferenceGuard,
                diaryDirectMediaUploadService,
                null,
                null);
    }

    @Autowired
    public ImageService(
            PostImageRepository postImageRepo,
            CheerPostRepo postRepo,
            StorageStrategy storageStrategy,
            ImageValidator validator,
            StorageConfig config,
            CurrentUser currentUser,
            PermissionValidator permissionValidator,
            CacheManager cacheManager,
            StringRedisTemplate stringRedisTemplate,
            com.example.common.image.ImageUtil imageUtil,
            com.example.common.image.ImageOptimizationMetricsService metricsService,
            PublicVisibilityVerifier publicVisibilityVerifier,
            MediaObjectKeyGuard mediaObjectKeyGuard,
            CheerIndividualMediaDeletion individualMediaDeletion,
            PlatformTransactionManager transactionManager,
            MediaAssetRepository mediaAssetRepository,
            MediaAssetLinkRepository mediaAssetLinkRepository,
            CheerPostPurgeReferenceGuard purgeReferenceGuard,
            com.example.media.service.DiaryDirectMediaUploadService diaryDirectMediaUploadService,
            PostImageUrlCacheService postImageUrlCacheService,
            DiaryImageStorageService diaryImageStorageService) {
        this.postImageRepo = postImageRepo;
        this.postRepo = postRepo;
        this.storageStrategy = storageStrategy;
        this.validator = validator;
        this.config = config;
        this.currentUser = currentUser;
        this.permissionValidator = permissionValidator;
        this.imageUtil = imageUtil;
        this.metricsService = metricsService;
        this.publicVisibilityVerifier = publicVisibilityVerifier;
        this.mediaObjectKeyGuard = mediaObjectKeyGuard;
        this.individualMediaDeletion = individualMediaDeletion;
        this.transactionManager = transactionManager;
        this.mediaAssetRepository = mediaAssetRepository;
        this.mediaAssetLinkRepository = mediaAssetLinkRepository;
        this.purgeReferenceGuard = purgeReferenceGuard;
        this.postImageUrlCacheService = postImageUrlCacheService != null
                ? postImageUrlCacheService
                : new PostImageUrlCacheService(cacheManager, stringRedisTemplate);
        this.diaryImageStorageService = diaryImageStorageService != null
                ? diaryImageStorageService
                : new DiaryImageStorageService(
                        storageStrategy,
                        validator,
                        config,
                        imageUtil,
                        metricsService,
                        mediaObjectKeyGuard,
                        diaryDirectMediaUploadService);
    }

    @PreDestroy
    void shutdownImageUploadExecutor() {
        ExecutorService executor = imageUploadExecutor;
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    void setImageUploadExecutorForTest(ExecutorService executor) {
        ExecutorService previous = imageUploadExecutor;
        if (previous != null && previous != executor) {
            previous.shutdownNow();
        }
        imageUploadExecutor = Objects.requireNonNull(executor);
    }

    void setImageUploadMeterRegistryForTest(MeterRegistry meterRegistry) {
        this.imageUploadMeterRegistry = meterRegistry;
        this.imageUploadExecutorMetricsRegistered = false;
    }

    /**
     * 게시글 이미지 업로드 (여러 파일)
     */
    @CacheEvict(value = POST_IMAGE_URLS, key = "#postId")
    @Transactional
    public List<PostImageDto> uploadPostImages(Long postId, List<MultipartFile> files) {
        int fileCount = files == null ? 0 : files.size();
        log.info("이미지 업로드 시작 (Parallel): postId={}, 파일 수={}", postId, fileCount);
        metricsService.recordRequest("cheer_post");
        metricsService.recordLegacyEndpoint("cheer_post_images");
        UserEntity me = currentUser.get();
        CheerPost post = findPostByIdForImageWrite(postId);

        // 권한 체크: 작성자 또는 관리자만
        permissionValidator.validateOwnerOrAdmin(me, post.getAuthor(), "이미지 업로드");

        // 현재 이미지 개수 확인
        long currentCount = postImageRepo.countByPostId(Objects.requireNonNull(postId).longValue());
        log.debug("현재 저장된 이미지 수: {}", currentCount);
        try {
            validator.validateFiles(files, (int) currentCount);
        } catch (IllegalArgumentException e) {
            metricsService.recordReject("cheer_post", "invalid_post_image_request");
            throw new BadRequestBusinessException("INVALID_POST_IMAGE_REQUEST", e.getMessage());
        }

        Long ownerId = Objects.requireNonNull(post.getAuthor().getId());

        // 1. Parallel Process & Upload
        List<CompletableFuture<UploadResult>> futures = files.stream()
                .map(file -> CompletableFuture.supplyAsync(() -> {
                    try {
                        // 1. 서버 사이드 이미지 압축 및 WebP 변환
                        var processed = imageUtil.process(file, "cheer_post");
                        log.debug("이미지 처리 완료: 원본={}bytes -> 처리후={}bytes ({})",
                                file.getSize(), processed.getSize(), processed.getExtension());

                        // 스토리지 경로 생성
                        String storagePath = managedCheerObjectKey(ownerId, processed.getExtension());

                        // 2. 스토리지 업로드 (Blocking IO in Async Thread)
                        log.debug("Parallel Upload Start: path={}", storagePath);

                        // StorageStrategy.uploadBytes returns Mono<String> (path)
                        String uploadedPath = storageStrategy.uploadBytes(
                                processed.getBytes(),
                                processed.getContentType(),
                                config.getCheerBucket(),
                                storagePath)
                                .block();

                        if (uploadedPath == null) {
                            throw new RuntimeException("스토리지 업로드 결과가 null입니다.");
                        }

                        log.debug("Parallel Upload Success: path={}", uploadedPath);
                        return new UploadResult(uploadedPath, processed);
                    } catch (Exception e) {
                        throw new RuntimeException("Async Upload Failed: " + file.getOriginalFilename(), e);
                    }
                }, imageUploadExecutor()))
                .toList();

        // 2. Wait for All & Handle Failures
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } catch (Exception e) {
            log.error("병렬 업로드 중 오류 발생. 보상 삭제 수행.", e);
            // 성공한 파일들만 추출하여 삭제
            List<String> pathsToDelete = futures.stream()
                    .filter(f -> !f.isCompletedExceptionally() && f.getNow(null) != null)
                    .map(f -> f.getNow(null).path())
                    .toList();

            compensateUploadFailure(pathsToDelete);
            throw new InternalServerBusinessException("POST_IMAGE_UPLOAD_FAILED", "이미지 업로드 중 오류가 발생했습니다.");
        }

        // 3. DB Save (one transaction for the asset, its link and the image row)
        List<UploadResult> results = futures.stream().map(CompletableFuture::join).toList();

        List<PostImageDto> uploadedImages;
        try {
            uploadedImages = inImageUrlTransaction(() -> savePostImages(post, ownerId, results));
        } catch (RuntimeException e) {
            compensateUploadFailure(results.stream().map(UploadResult::path).toList());
            throw new InternalServerBusinessException("POST_IMAGE_UPLOAD_FAILED", "이미지 업로드 중 오류가 발생했습니다.");
        }

        log.info("이미지 업로드 완료: postId={}, 성공 {}개", postId, uploadedImages.size());
        return uploadedImages;
    }

    /**
     * 게시글 이미지 목록 조회
     * Keep the parent lock through URL creation and response construction.
     */
    public List<PostImageDto> listPostImages(Long postId) {
        return inImageUrlTransaction(() -> listPostImagesInCurrentTransaction(postId, null));
    }

    public List<PostImageDto> listPostImages(Long postId, Long viewerId) {
        return inImageUrlTransaction(() -> listPostImagesInCurrentTransaction(postId, viewerId));
    }

    private List<PostImageDto> listPostImagesInCurrentTransaction(Long postId, Long viewerId) {
        CheerPost post = requireAccessiblePost(postId);
        publicVisibilityVerifier.validate(post.getAuthor(), viewerId, "게시글");
        List<PostImage> images = postImageRepo.findByPostIdOrderByCreatedAtAsc(postId);

        return images.stream()
                .map(image -> new PostImageDto(
                        image.getId(),
                        image.getStoragePath(),
                        image.getMimeType(),
                        image.getBytes(),
                        image.getIsThumbnail(),
                        generateSignedUrl(image.getStoragePath())))
                .toList();
    }

    /**
     * 게시글의 이미지 object key 목록 조회 (DTO 변환용)
     */
    @Transactional(readOnly = true)
    public List<String> getPostImageKeys(Long postId) {
        log.debug("이미지 경로 조회 시작: postId={}", postId);
        List<PostImage> images = postImageRepo.findByPostIdOrderByCreatedAtAsc(postId);
        log.debug("DB에서 조회된 이미지 수: {}", images.size());

        List<String> keys = images.stream()
                .map(PostImage::getStoragePath)
                .filter(path -> path != null && !path.isEmpty())
                .toList();

        log.info("이미지 경로 조회 완료: postId={}, 총 {}개", postId, keys.size());
        return keys;
    }

    /**
     * 게시글의 이미지 서명 URL 목록 조회 (DTO 변환용)
     * 캐싱: postId 기준으로 Redis 문자열 JSON 캐시에 저장
     * Keep the parent lock through cached or newly generated URL return.
     */
    public List<String> getPostImageUrls(Long postId) {
        return inImageUrlTransaction(() -> getPostImageUrlsInCurrentTransaction(postId));
    }

    private List<String> getPostImageUrlsInCurrentTransaction(Long postId) {
        try {
            requireAccessiblePost(postId);
        } catch (NotFoundBusinessException exception) {
            return Collections.emptyList();
        }
        List<String> cached = postImageUrlCacheService.getCachedPostImageUrls(postId);
        if (cached != null) {
            return cached;
        }

        log.debug("이미지 URL 조회 시작: postId={}", postId);
        List<PostImage> images = postImageRepo.findByPostIdOrderByCreatedAtAsc(postId);
        log.debug("DB에서 조회된 이미지 수: {}", images.size());

        List<String> urls = images.stream()
                .map(image -> {
                    String url = generateSignedUrl(image.getStoragePath());
                    log.debug("이미지 URL 생성: path={}, url={}", image.getStoragePath(), url != null ? "성공" : "실패");
                    return url;
                })
                .filter(url -> url != null && !url.isEmpty())
                .toList();

        postImageUrlCacheService.cachePostImageUrls(postId, urls);
        log.info("이미지 URL 조회 완료: postId={}, 총 {}개", postId, urls.size());
        return urls;
    }

    /**
     * 여러 게시글의 이미지 URL 목록 조회 (목록 페이지용)
     * - 캐시에 존재하는 경우 재사용
     * - 없는 경우에만 일괄 조회 후 캐싱
     */
    public Map<Long, List<String>> getPostImageUrlsByPostIds(List<Long> postIds) {
        return inImageUrlTransaction(() -> getPostImageUrlsByPostIdsInCurrentTransaction(postIds));
    }

    private Map<Long, List<String>> getPostImageUrlsByPostIdsInCurrentTransaction(List<Long> postIds) {
        Map<Long, List<String>> result = new HashMap<>();
        if (postIds == null || postIds.isEmpty()) {
            return result;
        }

        List<Long> requestedPostIds = postIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        List<Long> activePostIds = new ArrayList<>();
        for (Long postId : requestedPostIds) {
            if (postRepo.findByIdForWrite(postId).isPresent()) {
                activePostIds.add(postId);
            } else {
                result.put(postId, Collections.emptyList());
            }
        }

        List<Long> missingPostIds = new ArrayList<>();

        for (Long postId : activePostIds) {
            List<String> cached = postImageUrlCacheService.getCachedPostImageUrls(postId);
            if (cached != null) {
                result.put(postId, cached);
            } else {
                missingPostIds.add(postId);
            }
        }

        if (missingPostIds.isEmpty()) {
            return result;
        }

        List<PostImage> images = postImageRepo.findByPostIdInOrderByPostIdAscCreatedAtAsc(missingPostIds);
        Map<Long, List<String>> groupedUrls = new HashMap<>();
        record ImageUrlSource(Long postId, String storagePath) {
        }
        record SignedUrlResult(Long postId, String url) {
        }

        List<ImageUrlSource> imageUrlSources = images.stream()
                .filter(image -> image != null && image.getPost() != null && image.getPost().getId() != null)
                .map(image -> new ImageUrlSource(image.getPost().getId(), image.getStoragePath()))
                .toList();

        List<CompletableFuture<SignedUrlResult>> signedUrlFutures = imageUrlSources.stream()
                .map(source -> CompletableFuture.supplyAsync(() -> {
                    String url = generateSignedUrl(source.storagePath());
                    if (url != null && !url.isEmpty()) {
                        return new SignedUrlResult(source.postId(), url);
                    }
                    return null;
                }, imageUploadExecutor()))
                .toList();

        for (CompletableFuture<SignedUrlResult> signedUrlFuture : signedUrlFutures) {
            SignedUrlResult signedUrl = signedUrlFuture.join();
            if (signedUrl != null) {
                groupedUrls.computeIfAbsent(signedUrl.postId(), key -> new ArrayList<>())
                        .add(signedUrl.url());
            }
        }

        for (Long postId : missingPostIds) {
            List<String> urls = groupedUrls.getOrDefault(postId, Collections.emptyList());
            result.put(postId, urls);
            postImageUrlCacheService.cachePostImageUrls(postId, urls);
        }

        return result;
    }

    /**
     * 이미지 삭제
     */
    @Transactional
    public void deleteImage(Long imageId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("이미지 삭제는 쓰기 트랜잭션에서만 가능합니다.");
        }
        inImageUrlTransaction(() -> {
            UserEntity me = currentUser.get();
            PostImage initialImage = findPostImageById(imageId);
            Long postId = Objects.requireNonNull(initialImage.getPost().getId());

            // Reject unauthorized requests before taking the post lock, then recheck against the locked row.
            rejectUnauthorizedBeforeLock(me, initialImage, "이미지 삭제");
            String initialPath = initialImage.getStoragePath();
            Long initialAuthorId = initialImage.getPost().getAuthor().getId();
            CheerIndividualMediaDeletion.Candidate candidate = MediaDomain.CHEER.isManagedPath(initialPath)
                    ? individualMediaDeletion.lockOwners(initialPath, initialAuthorId) : null;
            CheerPost post = requireAccessiblePost(postId);
            permissionValidator.validateOwnerOrAdmin(me, post.getAuthor(), "이미지 삭제");
            if (!Objects.equals(initialAuthorId, post.getAuthor().getId())) {
                throw new com.example.common.exception.ConflictBusinessException(
                        "POST_OWNER_CHANGED", "게시글 작성자가 변경되어 다시 시도해주세요.");
            }

            // Re-query after acquiring the parent lock so a concurrent delete cannot reuse a stale entity.
            PostImage image = postImageRepo.findByIdAndPostId(imageId, postId)
                    .orElseThrow(() -> new NotFoundBusinessException("POST_IMAGE_NOT_FOUND", "이미지를 찾을 수 없습니다."));
            String storagePath = image.getStoragePath();

            if (candidate != null) {
                individualMediaDeletion.reserve(candidate, postId, imageId, storagePath);
            } else {
                // Legacy paths still require a durable, reference-aware deletion protocol.
                throw new com.example.common.exception.ConflictBusinessException(
                        "LEGACY_CHEER_MEDIA_DELETE_UNAVAILABLE", "이전 형식 이미지는 현재 삭제할 수 없습니다.");
            }
            postImageRepo.delete(image);

            // Strict in-transaction eviction (fails closed) plus the after-commit pass; same as account anonymization.
            evictPostImageUrlCache(postId);
            postImageUrlCacheService.evictSignedUrlCache(storagePath);
            return null;
        });
    }

    /**
     * Drops the cached image URL list for a post whose images were removed outside the normal delete path, such as
     * account anonymization. Without this, the cached signed URLs keep resolving until their cache TTL runs out.
     */

    public void evictPostImageUrlCache(Long postId) {
        postImageUrlCacheService.evictPostImageUrlCache(postId);
    }

    /**
     * 게시글의 모든 이미지 삭제 (스토리지 삭제 및 캐시 초기화)
     * DB 데이터는 CheerPost 삭제 시 Cascade로 삭제됨을 가정하거나, 필요 시 여기서 삭제
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean deleteImagesByPostId(Long postId) {
        log.info("게시글 이미지 일괄 삭제 시작: postId={}", postId);
        List<PostImage> images = postImageRepo.findByPostIdOrderByCreatedAtAsc(postId);

        if (images.isEmpty()) {
            log.debug("삭제할 이미지가 없습니다.");
            return true;
        }

        // Check the whole batch before deleting anything, so a shared object leaves the post retryable.
        for (PostImage image : images) {
            // Other media writers are not yet serialized with post storage deletion.
            if (com.example.cheerboard.storage.strategy.StorageObjectKey.isWithinResolvedPrefix(
                    config.getCheerBucket(), image.getStoragePath(), "diary/")
                    || com.example.cheerboard.storage.strategy.StorageObjectKey.isWithinResolvedPrefix(
                            config.getCheerBucket(), image.getStoragePath(), "media/diary/")
                    || com.example.cheerboard.storage.strategy.StorageObjectKey.isWithinResolvedPrefix(
                            config.getCheerBucket(), image.getStoragePath(), "chat/")
                    || com.example.cheerboard.storage.strategy.StorageObjectKey.isWithinResolvedPrefix(
                            config.getCheerBucket(), image.getStoragePath(), "media/chat/")
                    || com.example.cheerboard.storage.strategy.StorageObjectKey.isWithinResolvedPrefix(
                            config.getCheerBucket(), image.getStoragePath(), "profiles/")
                    || com.example.cheerboard.storage.strategy.StorageObjectKey.isWithinResolvedPrefix(
                            config.getCheerBucket(), image.getStoragePath(), "media/profile/")
                    || com.example.cheerboard.storage.strategy.StorageObjectKey.isWithinResolvedPrefix(
                            config.getCheerBucket(), image.getStoragePath(), "media/profile-feed/")
                    || com.example.cheerboard.storage.strategy.StorageObjectKey.isWithinResolvedPrefix(
                            config.getCheerBucket(), image.getStoragePath(), "media/seat-view/")) {
                log.warn("공유 가능 이미지의 정리를 연기합니다: postId={}", postId);
                return false;
            }
            if (purgeReferenceGuard.hasOtherReferences(postId, image.getStoragePath())) {
                log.warn("게시글 이미지가 다른 참조에서 사용 중입니다. 정리를 연기합니다: postId={}", postId);
                return false;
            }
        }

        boolean allSuccess = true;

        // 스토리지 삭제
        for (PostImage image : images) {
            try {
                storageStrategy.deleteChecked(config.getCheerBucket(), image.getStoragePath()).block();
                // 개별 Signed URL 캐시 무효화
                postImageUrlCacheService.evictSignedUrlCache(image.getStoragePath());
            } catch (Exception e) {
                log.error("스토리지 이미지 삭제 실패: path={}, error={}", image.getStoragePath(), e.getMessage());
                allSuccess = false;
            }
        }

        // 게시글 이미지 목록 캐시 무효화
        postImageUrlCacheService.evictPostImageCache(postId);

        return allSuccess;
    }

    /**
     * 개별 Signed URL 캐시 무효화

    /**
     * 서명 URL 갱신
     */

    public SignedUrlDto renewSignedUrl(Long imageId) {
        return inImageUrlTransaction(() -> {
            UserEntity me = currentUser.get();
            PostImage initialImage = findPostImageById(imageId);
            Long postId = Objects.requireNonNull(initialImage.getPost().getId());
            // Reject unauthorized requests before taking the post lock, then recheck against the locked row.
            rejectUnauthorizedBeforeLock(me, initialImage, "이미지 서명 URL 갱신");
            CheerPost post = requireAccessiblePost(postId);
            permissionValidator.validateOwnerOrAdmin(me, post.getAuthor(), "이미지 서명 URL 갱신");
            PostImage image = postImageRepo.findByIdAndPostId(imageId, postId)
                    .orElseThrow(() -> new NotFoundBusinessException("POST_IMAGE_NOT_FOUND", "이미지를 찾을 수 없습니다."));

            String signedUrl = generateSignedUrl(image.getStoragePath());
            Instant expiresAt = Instant.now().plusSeconds(config.getSignedUrlTtlSeconds());

            return new SignedUrlDto(signedUrl, expiresAt);
        });
    }

    /**
     * 썸네일로 지정
     * - 기존 썸네일이 있으면 해제하고 새로 지정
     */
    public PostImageDto markAsThumbnail(Long imageId) {
        return inImageUrlTransaction(() -> {
            UserEntity me = currentUser.get();
            PostImage initialImage = findPostImageById(imageId);
            Long postId = Objects.requireNonNull(initialImage.getPost().getId());

            // 권한 체크: 락을 잡기 전에 먼저 거절하고, 락 이후 최신 작성자 기준으로 다시 확인한다.
            rejectUnauthorizedBeforeLock(me, initialImage, "썸네일 지정");
            CheerPost post = requireAccessiblePost(postId);
            permissionValidator.validateOwnerOrAdmin(me, post.getAuthor(), "썸네일 지정");
            PostImage image = postImageRepo.findByIdAndPostId(imageId, postId)
                    .orElseThrow(() -> new NotFoundBusinessException("POST_IMAGE_NOT_FOUND", "이미지를 찾을 수 없습니다."));

            // 기존 썸네일 해제
            postImageRepo.findByPostIdAndIsThumbnailTrue(post.getId())
                    .ifPresent(oldThumbnail -> {
                        oldThumbnail.setIsThumbnail(false);
                        postImageRepo.save(oldThumbnail);
                    });

            // 새 썸네일 지정
            image.setIsThumbnail(true);
            postImageRepo.save(image);

            return new PostImageDto(
                    image.getId(),
                    image.getStoragePath(),
                    image.getMimeType(),
                    image.getBytes(),
                    image.getIsThumbnail(),
                    generateSignedUrl(image.getStoragePath()));
        });
    }

    /**
     * 스토리지 경로 생성
     * 형식: posts/{postId}/{uuid}.{ext} 또는 comments/{commentId}/{uuid}.{ext}
     */
    /** Cheer objects use the managed {@code media/cheer/} layout so reference-aware deletion can reserve them. */
    private String managedCheerObjectKey(Long ownerId, String extension) {
        return "media/cheer/" + ownerId + "/" + UUID.randomUUID() + "." + extension;
    }

    private List<PostImageDto> savePostImages(CheerPost post, Long ownerId, List<UploadResult> results) {
        LocalDateTime now = LocalDateTime.now();
        List<PostImageDto> saved = new ArrayList<>();
        for (UploadResult res : results) {
            MediaAsset asset = mediaAssetRepository.saveAndFlush(MediaAsset.builder()
                    .ownerUserId(ownerId)
                    .domain(MediaDomain.CHEER)
                    .status(MediaAssetStatus.READY)
                    .declaredContentType(res.info().getContentType())
                    .declaredBytes(res.info().getSize())
                    // Dimensions are not recorded on this upload path.
                    .declaredWidth(0)
                    .declaredHeight(0)
                    .stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                    .objectKey(res.path())
                    .storedContentType(res.info().getContentType())
                    .storedBytes(res.info().getSize())
                    .uploadExpiresAt(now.plusHours(1))
                    .finalizedAt(now)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            mediaAssetLinkRepository.saveAndFlush(MediaAssetLink.builder()
                    .assetId(asset.getId())
                    .asset(asset)
                    .domain(MediaDomain.CHEER)
                    .entityId(post.getId())
                    .role(MediaLinkRole.CHEER_IMAGE)
                    .build());

            PostImage image = PostImage.builder()
                    .post(post)
                    .storagePath(res.path())
                    .mimeType(res.info().getContentType())
                    .bytes(res.info().getSize())
                    .isThumbnail(false)
                    .build();
            postImageRepo.save(Objects.requireNonNull(image));
            log.info("DB 저장 성공: imageId={}, path={}", image.getId(), res.path());

            saved.add(new PostImageDto(
                    image.getId(),
                    image.getStoragePath(),
                    image.getMimeType(),
                    image.getBytes(),
                    image.getIsThumbnail(),
                    generateSignedUrl(image.getStoragePath())));
        }
        return saved;
    }

    /**
     * 서명 URL 생성
     */
    private String generateSignedUrl(String storagePath) {
        String cached = postImageUrlCacheService.getCachedSignedUrl(storagePath, config.getCheerBucket());
        if (cached != null) {
            return cached;
        }
        try {
            // Storage strategy handles provider-specific URL generation.
            String url = storageStrategy.getUrl(config.getCheerBucket(), storagePath,
                    config.getSignedUrlTtlSeconds()).block();

            postImageUrlCacheService.cacheSignedUrl(storagePath, url);
            return url;
        } catch (Exception e) {
            log.error("URL generation failed for path: {}", storagePath, e);
            return null;
        }
    }

    /**
     * 업로드 실패 시 보상 트랜잭션: 이미 업로드된 파일들 삭제
     */
    private void compensateUploadFailure(List<String> uploadedPaths) {
        for (String path : uploadedPaths) {
            try {
                storageStrategy.delete(config.getCheerBucket(), path).block();
                log.info("보상 삭제 성공: path={}", path);
            } catch (Exception e) {
                log.error("보상 삭제 실패: path={}", path, e);
            }
        }
    }

    private CheerPost findPostByIdForImageWrite(Long postId) {
        return postRepo.findByIdForWrite(Objects.requireNonNull(postId))
                .orElseThrow(() -> new NotFoundBusinessException("CHEER_POST_NOT_FOUND", "게시글을 찾을 수 없습니다."));
    }

    /**
     * 게시글 락을 잡기 전에 권한 없는 요청을 거절한다. PostImage.post 는 지연 로딩이고 CheerPost 에는
     * 소프트 삭제 제한이 있어, 삭제된 게시글의 작성자를 읽으면 EntityNotFoundException 이 나므로
     * 락 이후 경로와 같은 404 로 맞춘다.
     */
    private void rejectUnauthorizedBeforeLock(UserEntity me, PostImage image, String action) {
        UserEntity author;
        try {
            author = image.getPost().getAuthor();
        } catch (EntityNotFoundException ex) {
            throw new NotFoundBusinessException("CHEER_POST_NOT_FOUND", "게시글을 찾을 수 없습니다.");
        }
        permissionValidator.validateOwnerOrAdmin(me, author, action);
    }

    private CheerPost requireAccessiblePost(Long postId) {
        return findPostByIdForImageWrite(postId);
    }

    private <T> T inImageUrlTransaction(Supplier<T> operation) {
        // Join a writable caller transaction to avoid re-locking a row it already holds.
        // Otherwise suspend any read-only caller and acquire the lock in a writable transaction.
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            return operation.get();
        }

        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
        transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactionTemplate.setReadOnly(false);
        return transactionTemplate.execute(status -> operation.get());
    }

    private PostImage findPostImageById(Long imageId) {
        return postImageRepo.findById(Objects.requireNonNull(imageId))
                .orElseThrow(() -> new NotFoundBusinessException("POST_IMAGE_NOT_FOUND", "이미지를 찾을 수 없습니다."));
    }

    // 다이어리 스토리지

    /**
     * 다이어리 이미지 업로드 (0개, 1개, 여러 개 모두 처리)
     */

    private ExecutorService imageUploadExecutor() {
        ExecutorService localExecutor = imageUploadExecutor;
        if (localExecutor != null) {
            return localExecutor;
        }

        synchronized (this) {
            if (imageUploadExecutor == null) {
                imageUploadExecutor = createImageUploadExecutor();
            }
            return imageUploadExecutor;
        }
    }

    private ExecutorService createImageUploadExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                DEFAULT_IMAGE_UPLOAD_THREADS,
                DEFAULT_IMAGE_UPLOAD_THREADS,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(DEFAULT_IMAGE_UPLOAD_QUEUE_CAPACITY),
                imageUploadThreadFactory(),
                new ThreadPoolExecutor.CallerRunsPolicy());
        executor.allowCoreThreadTimeOut(true);
        registerImageUploadExecutorMetrics(executor);
        return executor;
    }

    private void registerImageUploadExecutorMetrics(ThreadPoolExecutor executor) {
        MeterRegistry registry = imageUploadMeterRegistry;
        if (registry == null || imageUploadExecutorMetricsRegistered) {
            return;
        }
        Gauge.builder("image_upload_executor_active", executor, ThreadPoolExecutor::getActiveCount)
                .description("Active image upload/storage executor threads")
                .tag("executor", "image_upload")
                .register(registry);
        Gauge.builder("image_upload_executor_limit", executor, ThreadPoolExecutor::getMaximumPoolSize)
                .description("Maximum image upload/storage executor threads")
                .tag("executor", "image_upload")
                .register(registry);
        Gauge.builder("image_upload_executor_queued", executor, value -> value.getQueue().size())
                .description("Queued image upload/storage executor tasks")
                .tag("executor", "image_upload")
                .register(registry);
        Gauge.builder(
                        "image_upload_executor_queue_capacity",
                        executor,
                        value -> value.getQueue().size() + value.getQueue().remainingCapacity())
                .description("Image upload/storage executor queue capacity")
                .tag("executor", "image_upload")
                .register(registry);
        imageUploadExecutorMetricsRegistered = true;
    }

    private ThreadFactory imageUploadThreadFactory() {
        return runnable -> {
            Thread thread = new Thread(
                    runnable,
                    "image-upload-" + IMAGE_UPLOAD_THREAD_SEQUENCE.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * 다이어리 이미지 삭제 (0개, 1개, 여러 개 모두 처리)
     */

    @Transactional
    public Mono<List<String>> uploadDiaryImages(Long userId, Long diaryId, List<MultipartFile> files) {
        return diaryImageStorageService.uploadDiaryImages(userId, diaryId, files, imageUploadExecutor());
    }

    @Transactional
    Mono<Void> deleteDiaryImagesUnchecked(List<String> storagePaths) {
        return diaryImageStorageService.deleteDiaryImagesUnchecked(storagePaths);
    }

    @Deprecated(forRemoval = false)
    public Mono<Void> deleteDiaryImages(List<String> storagePaths) {
        return diaryImageStorageService.deleteDiaryImages(storagePaths);
    }

    @Transactional
    public Mono<Void> deleteDiaryImages(List<String> storagePaths, Long ownerUserId, Long diaryId) {
        return diaryImageStorageService.deleteDiaryImages(storagePaths, ownerUserId, diaryId);
    }

    public boolean sameDiaryStorageObject(String first, String second) {
        return diaryImageStorageService.sameDiaryStorageObject(first, second);
    }

    Mono<List<String>> getDiaryImageSignedUrlsUnchecked(List<String> storagePaths) {
        return diaryImageStorageService.getDiaryImageSignedUrlsUnchecked(storagePaths);
    }

    @Deprecated(forRemoval = false)
    public Mono<List<String>> getDiaryImageSignedUrls(List<String> storagePaths) {
        return diaryImageStorageService.getDiaryImageSignedUrls(storagePaths);
    }

    public Mono<List<String>> getDiaryImageSignedUrls(List<String> storagePaths, Long ownerUserId, Long diaryId) {
        return diaryImageStorageService.getDiaryImageSignedUrls(storagePaths, ownerUserId, diaryId);
    }

    public Mono<List<String>> getDiaryImageSignedUrls(
            List<String> storagePaths,
            Long ownerUserId,
            Long diaryId,
            int expiresInSeconds) {
        return diaryImageStorageService.getDiaryImageSignedUrls(
                storagePaths, ownerUserId, diaryId, expiresInSeconds);
    }

    public Mono<List<String>> getSeatViewImageSignedUrls(
            List<String> storagePaths,
            Long ownerUserId,
            Long seatViewId) {
        return diaryImageStorageService.getSeatViewImageSignedUrls(storagePaths, ownerUserId, seatViewId);
    }

    public Mono<List<String>> getSeatViewImageSignedUrls(
            List<String> storagePaths,
            Long ownerUserId,
            Long seatViewId,
            int expiresInSeconds) {
        return diaryImageStorageService.getSeatViewImageSignedUrls(
                storagePaths, ownerUserId, seatViewId, expiresInSeconds);
    }

    public List<String> normalizeDiaryStoragePaths(List<String> storagePaths) {
        return diaryImageStorageService.normalizeDiaryStoragePaths(storagePaths);
    }

    public List<String> normalizeDiaryStoragePathsForWrite(
            List<String> storagePaths,
            Long ownerUserId,
            Long diaryId,
            boolean allowLegacy) {
        return diaryImageStorageService.normalizeDiaryStoragePathsForWrite(
                storagePaths, ownerUserId, diaryId, allowLegacy);
    }

    public String normalizeDiaryStoragePath(String pathOrUrl) {
        return diaryImageStorageService.normalizeDiaryStoragePath(pathOrUrl);
    }

    @Deprecated(forRemoval = false)
    public byte[] downloadDiaryImageBytes(String pathOrUrl) {
        return diaryImageStorageService.downloadDiaryImageBytes(pathOrUrl);
    }

    public byte[] downloadDiaryImageBytesForUser(String pathOrUrl, Long ownerUserId, Long diaryId) {
        return diaryImageStorageService.downloadDiaryImageBytesForUser(pathOrUrl, ownerUserId, diaryId);
    }
}
