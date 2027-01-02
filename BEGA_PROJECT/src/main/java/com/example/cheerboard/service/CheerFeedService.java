package com.example.cheerboard.service;

import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.PostType;
import com.example.cheerboard.dto.LinkedContentRes;
import com.example.cheerboard.dto.PostChangesResponse;
import com.example.cheerboard.dto.PostLightweightSummaryRes;
import com.example.cheerboard.dto.PostSummaryRes;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.storage.service.ImageService;
import com.example.profile.storage.service.ProfileImageService;
import com.example.auth.entity.UserEntity;
import com.example.auth.service.BlockService;
import com.example.auth.service.FollowService;
import com.example.auth.service.PublicVisibilityVerifier;
import com.example.auth.service.UserService;
import com.example.kbo.util.TeamCodeNormalizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import static com.example.cheerboard.service.CheerFeedSpecificationBuilder.*;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Slf4j
@Service
public class CheerFeedService {

    private static final int DEFAULT_FEED_ENRICHMENT_MAX_CONCURRENCY = 32;
    private static final long DEFAULT_FEED_ENRICHMENT_PERMIT_WAIT_TIMEOUT_MS = 50L;
    private static final long DEFAULT_FEED_ENRICHMENT_TASK_TIMEOUT_MS = 800L;
    private static final int DEFAULT_CHANGES_POLL_MAX_SCAN_SIZE = 200;

    private final CheerPostRepo postRepo;
    private final CheerInteractionService interactionService;
    private final ImageService imageService;
    private final RedisPostService redisPostService;
    private final PopularFeedScoringService popularFeedScoringService;
    private final FollowService followService;
    private final BlockService blockService;
    private final PublicVisibilityVerifier publicVisibilityVerifier;
    private final UserService userService;
    private final PermissionValidator permissionValidator;
    private final PostDtoMapper postDtoMapper;
    private final com.example.cheerboard.repo.CheerBookmarkRepo bookmarkRepo;
    private final CheerMonitoringMetricsService metricsService;
    private final CheerLinkedPostService linkedPostService;
    private final CheerHotPostService cheerHotPostService;
    private final CheerFeedEnrichmentBulkhead enrichmentBulkhead;
    private final CheerFeedFallbackMapper fallbackMapper;

    public CheerFeedService(
            CheerPostRepo postRepo,
            CheerInteractionService interactionService,
            ImageService imageService,
            RedisPostService redisPostService,
            PopularFeedScoringService popularFeedScoringService,
            FollowService followService,
            BlockService blockService,
            PublicVisibilityVerifier publicVisibilityVerifier,
            UserService userService,
            PermissionValidator permissionValidator,
            PostDtoMapper postDtoMapper,
            ProfileImageService profileImageService,
            com.example.cheerboard.repo.CheerBookmarkRepo bookmarkRepo,
            CheerMonitoringMetricsService metricsService,
            CheerLinkedPostService linkedPostService) {
        this(
                postRepo,
                interactionService,
                imageService,
                redisPostService,
                popularFeedScoringService,
                followService,
                blockService,
                publicVisibilityVerifier,
                userService,
                permissionValidator,
                postDtoMapper,
                profileImageService,
                bookmarkRepo,
                metricsService,
                linkedPostService,
                null);
    }

    @Autowired
    public CheerFeedService(
            CheerPostRepo postRepo,
            CheerInteractionService interactionService,
            ImageService imageService,
            RedisPostService redisPostService,
            PopularFeedScoringService popularFeedScoringService,
            FollowService followService,
            BlockService blockService,
            PublicVisibilityVerifier publicVisibilityVerifier,
            UserService userService,
            PermissionValidator permissionValidator,
            PostDtoMapper postDtoMapper,
            ProfileImageService profileImageService,
            com.example.cheerboard.repo.CheerBookmarkRepo bookmarkRepo,
            CheerMonitoringMetricsService metricsService,
            CheerLinkedPostService linkedPostService,
            CheerHotPostService cheerHotPostService) {
        this.postRepo = postRepo;
        this.interactionService = interactionService;
        this.imageService = imageService;
        this.redisPostService = redisPostService;
        this.popularFeedScoringService = popularFeedScoringService;
        this.followService = followService;
        this.blockService = blockService;
        this.publicVisibilityVerifier = publicVisibilityVerifier;
        this.userService = userService;
        this.permissionValidator = permissionValidator;
        this.postDtoMapper = postDtoMapper;
        this.bookmarkRepo = bookmarkRepo;
        this.metricsService = metricsService;
        this.linkedPostService = linkedPostService;
        this.cheerHotPostService = cheerHotPostService != null
                ? cheerHotPostService
                : new CheerHotPostService(postRepo, redisPostService, popularFeedScoringService, followService);
        this.enrichmentBulkhead = new CheerFeedEnrichmentBulkhead(
                metricsService,
                DEFAULT_FEED_ENRICHMENT_MAX_CONCURRENCY,
                () -> feedEnrichmentMaxConcurrency,
                () -> feedEnrichmentPermitWaitTimeoutMs,
                () -> feedEnrichmentTaskTimeoutMs);
        this.fallbackMapper = new CheerFeedFallbackMapper(profileImageService, permissionValidator);
    }

    @Value("${app.cheer.feed.enrichment.max-concurrency:32}")
    private int feedEnrichmentMaxConcurrency = DEFAULT_FEED_ENRICHMENT_MAX_CONCURRENCY;

    @Value("${app.cheer.feed.enrichment.permit-wait-timeout-ms:50}")
    private long feedEnrichmentPermitWaitTimeoutMs = DEFAULT_FEED_ENRICHMENT_PERMIT_WAIT_TIMEOUT_MS;

    @Value("${app.cheer.feed.enrichment.task-timeout-ms:800}")
    private long feedEnrichmentTaskTimeoutMs = DEFAULT_FEED_ENRICHMENT_TASK_TIMEOUT_MS;

    @Value("${app.cheer.feed.changes.max-scan-size:200}")
    private int changesPollMaxScanSize = DEFAULT_CHANGES_POLL_MAX_SCAN_SIZE;

    @PostConstruct
    void registerFeedEnrichmentBulkheadMetrics() {
        metricsService.registerFeedEnrichmentBulkheadMetrics(
                this,
                CheerFeedService::activeFeedEnrichmentBulkheadPermits,
                CheerFeedService::feedEnrichmentBulkheadLimit);
    }

    @PreDestroy
    private void shutdownExecutor() {
        enrichmentBulkhead.shutdown();
    }

    /**
     * @DataJpaTest 등 동일 트랜잭션에서 결과를 검증해야 하는 테스트 전용 — 운영 코드에서 호출 금지.
     * Direct executor는 호출 스레드에서 작업을 실행하므로 비동기 타임아웃 동작을 재현하지 않는다.
     */
    public void setFeedEnrichmentExecutorForTest(ExecutorService executor) {
        enrichmentBulkhead.setExecutor(executor);
    }

    private <T> CompletableFuture<T> supplyEnrichmentAsync(Supplier<T> supplier, T fallback) {
        return enrichmentBulkhead.supplyAsync(supplier, fallback);
    }

    private double activeFeedEnrichmentBulkheadPermits() {
        return enrichmentBulkhead.activePermits();
    }

    private double feedEnrichmentBulkheadLimit() {
        return enrichmentBulkhead.limit();
    }

    // We need to resolve Normalized Team ID, so call utility directly or via helper

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> getBookmarkedPosts(Pageable pageable, UserEntity me) {
        if (me == null) {
            throw new AuthenticationCredentialsNotFoundException("로그인이 필요합니다.");
        }

        Page<com.example.cheerboard.domain.CheerPostBookmark> bookmarkPage = bookmarkRepo
                .findVisibleByUserIdOrderByCreatedAtDesc(me.getId(), me.getId(), pageable);

        Page<CheerPost> postPage = bookmarkPage.map(com.example.cheerboard.domain.CheerPostBookmark::getPost);
        return buildPostSummaryPage(postPage, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> list(String teamId, String postTypeStr, Pageable pageable, UserEntity me) {
        long startedAtNanos = System.nanoTime();
        String normalizedTeamId = resolveTeamFilter(teamId);

        try {
            if (normalizedTeamId != null && !normalizedTeamId.isBlank()) {
                if (me == null) {
                    throw new AuthenticationCredentialsNotFoundException("로그인 후 마이팀 게시판을 이용할 수 있습니다.");
                }
                permissionValidator.validateTeamAccess(me, normalizedTeamId, "게시글 조회");
            }

            PostType postType = null;
            if (postTypeStr != null && !postTypeStr.isBlank()) {
                try {
                    postType = PostType.valueOf(postTypeStr);
                } catch (IllegalArgumentException e) {
                    // Ignore
                }
            }

            Page<CheerPost> page = findVisibleFeedPage(normalizedTeamId, postType, pageable, me);
            Page<PostSummaryRes> response = buildPostSummaryPage(page, me);
            recordFeedRequest("feed", normalizedTeamId, postTypeStr, null, pageable, me, "success", startedAtNanos);
            return response;
        } catch (RuntimeException ex) {
            recordFeedRequest("feed", normalizedTeamId, postTypeStr, null, pageable, me, "failure", startedAtNanos);
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> search(String q, String teamId, Pageable pageable, UserEntity me) {
        long startedAtNanos = System.nanoTime();
        String normalizedTeamId = resolveTeamFilter(teamId);
        try {
            Specification<CheerPost> spec = notSimpleRepost()
                    .and(teamMatches(normalizedTeamId))
                    .and(contentContains(q))
                    .and(visibleToViewer(me));
            Page<CheerPost> page = postRepo.findAll(spec, pageable);

            Page<PostSummaryRes> response = buildPostSummaryPage(page, me);
            recordFeedRequest("search", normalizedTeamId, null, null, pageable, me, "success", startedAtNanos);
            return response;
        } catch (RuntimeException ex) {
            recordFeedRequest("search", normalizedTeamId, null, null, pageable, me, "failure", startedAtNanos);
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public Page<PostLightweightSummaryRes> listLightweight(String teamId, String postTypeStr, Pageable pageable,
            UserEntity me) {
        long startedAtNanos = System.nanoTime();
        String normalizedTeamId = resolveTeamFilter(teamId);
        try {
            if (normalizedTeamId != null && !normalizedTeamId.isBlank()) {
                if (me == null) {
                    throw new AuthenticationCredentialsNotFoundException("로그인 후 마이팀 게시판을 이용할 수 있습니다.");
                }
                permissionValidator.validateTeamAccess(me, normalizedTeamId, "게시글 조회");
            }

            PostType postType = null;
            if (postTypeStr != null && !postTypeStr.isBlank()) {
                try {
                    postType = PostType.valueOf(postTypeStr);
                } catch (IllegalArgumentException e) {
                    // Ignore
                }
            }

            Page<CheerPost> page = findVisibleFeedPage(normalizedTeamId, postType, pageable, me);
            List<CheerPost> visiblePosts = filterPostsWithAuthor(page.getContent());
            Map<Long, LinkedContentRes> linkedContentByPostId = resolveLinkedContent(visiblePosts);

            List<Long> postIds = !visiblePosts.isEmpty()
                    ? visiblePosts.stream().map(CheerPost::getId).toList()
                    : Collections.emptyList();
            List<UserEntity> feedProfileAuthors = fallbackMapper.feedProfileAuthors(visiblePosts);

            CompletableFuture<Map<Long, List<String>>> imageFuture = postIds.isEmpty()
                    ? CompletableFuture.completedFuture(Collections.emptyMap())
                    : supplyEnrichmentAsync(() -> getPostImageUrls(postIds), Collections.emptyMap());
            CompletableFuture<Map<Long, String>> feedProfileImageFuture = feedProfileAuthors.isEmpty()
                    ? CompletableFuture.completedFuture(Collections.emptyMap())
                    : supplyEnrichmentAsync(() -> fallbackMapper.resolveProfileImageUrls(feedProfileAuthors), Collections.emptyMap());
            CompletableFuture.allOf(imageFuture, feedProfileImageFuture).join();

            Map<Long, List<String>> imageUrlsByPostId = imageFuture.join();
            Map<Long, String> feedProfileImageUrls = feedProfileImageFuture.join();

            List<PostLightweightSummaryRes> content = visiblePosts.stream().map(post -> {
                try {
                    List<String> imageUrls = imageUrlsByPostId.getOrDefault(post.getId(), Collections.emptyList());
                    return postDtoMapper.toPostLightweightSummaryRes(
                            post, imageUrls, feedProfileImageUrls, linkedContentByPostId);
                } catch (Exception e) {
                    log.warn("Cheer lightweight feed enrichment failed for postId={}, fallback to minimal response",
                            post.getId(), e);
                    return buildFallbackPostLightweightSummary(
                            post, feedProfileImageUrls, linkedContentByPostId);
                }
            }).toList();

            Page<PostLightweightSummaryRes> response = new PageImpl<>(content, pageable, page.getTotalElements());
            recordFeedRequest(
                    "feed_lightweight",
                    normalizedTeamId,
                    postTypeStr,
                    null,
                    pageable,
                    me,
                    "success",
                    startedAtNanos);
            return response;
        } catch (RuntimeException ex) {
            recordFeedRequest(
                    "feed_lightweight",
                    normalizedTeamId,
                    postTypeStr,
                    null,
                    pageable,
                    me,
                    "failure",
                    startedAtNanos);
            throw ex;
        }
    }

    private PostLightweightSummaryRes buildFallbackPostLightweightSummary(
            CheerPost post,
            Map<Long, String> feedProfileImageUrls,
            Map<Long, LinkedContentRes> linkedContentByPostId) {
        return fallbackMapper.lightweightSummary(post, feedProfileImageUrls, linkedContentByPostId);
    }

    @Transactional(readOnly = true)
    public PostChangesResponse checkPostChanges(Long sinceId, String teamId, UserEntity me) {
        long startedAt = System.nanoTime();
        String normalizedTeamId = null;
        int scannedCount = 0;
        int visibleCount = 0;
        String result = "success";

        try {
            normalizedTeamId = resolveTeamFilter(teamId);
            if (normalizedTeamId != null && !normalizedTeamId.isBlank()) {
                if (me == null) {
                    throw new AuthenticationCredentialsNotFoundException("로그인 후 마이팀 게시판을 이용할 수 있습니다.");
                }
                permissionValidator.validateTeamAccess(me, normalizedTeamId, "게시글 조회");
            }

            long resolvedSinceId = sinceId != null ? sinceId : 0L;
            Pageable scanPageable = PageRequest.of(0, normalizedChangesPollMaxScanSize());
            List<CheerPost> scannedPosts = normalizedTeamId == null
                    ? postRepo.findNewPostsSinceOrderByIdAsc(resolvedSinceId, scanPageable)
                    : postRepo.findNewTeamPostsSinceOrderByIdAsc(resolvedSinceId, normalizedTeamId, scanPageable);
            scannedCount = scannedPosts.size();
            List<CheerPost> visibleNewPosts = filterVisiblePosts(scannedPosts, me);
            int newCount = visibleNewPosts.size();
            visibleCount = newCount;
            Long latestScannedId = scannedPosts.stream()
                    .map(CheerPost::getId)
                    .max(Long::compareTo)
                    .orElse(sinceId);

            return new PostChangesResponse(newCount, latestScannedId);
        } catch (RuntimeException e) {
            result = "failure";
            throw e;
        } finally {
            metricsService.recordPostChangesPolling(
                    normalizedTeamId != null,
                    scannedCount,
                    visibleCount,
                    System.nanoTime() - startedAt,
                    result);
        }
    }

    private int normalizedChangesPollMaxScanSize() {
        return Math.max(1, changesPollMaxScanSize);
    }

    private String resolveTeamFilter(String teamId) {
        String normalizedTeamId = TeamCodeNormalizer.normalize(teamId);
        if (normalizedTeamId == null || normalizedTeamId.isBlank()) {
            return null;
        }
        if ("ALL".equalsIgnoreCase(normalizedTeamId)) {
            return null;
        }
        return normalizedTeamId;
    }

    private void recordFeedRequest(
            String endpoint,
            String normalizedTeamId,
            String postType,
            String algorithm,
            Pageable pageable,
            UserEntity me,
            String result,
            long startedAtNanos) {
        metricsService.recordFeedRequest(
                endpoint,
                normalizedTeamId != null && !normalizedTeamId.isBlank(),
                postType,
                algorithm,
                me != null,
                pageable == null ? 0 : pageable.getPageSize(),
                result,
                System.nanoTime() - startedAtNanos);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> listFollowingPosts(Pageable pageable, UserEntity me) {
        if (me == null) {
            throw new AuthenticationCredentialsNotFoundException("로그인이 필요합니다.");
        }

        Specification<CheerPost> spec = followedBy(me.getId())
                .and(visibleToViewer(me));
        Page<CheerPost> page = postRepo.findAll(spec, pageable);
        return buildPostSummaryPage(page, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> listMyPosts(Pageable pageable, UserEntity me) {
        if (me == null) {
            throw new AuthenticationCredentialsNotFoundException("로그인이 필요합니다.");
        }

        Specification<CheerPost> spec = authorIdIn(List.of(me.getId()))
                .and(visibleToViewer(me));
        Page<CheerPost> page = postRepo.findAll(spec, pageable);
        return buildPostSummaryPage(page, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> listByUserHandle(String handle, Pageable pageable, UserEntity me) {
        Long viewerId = me != null ? me.getId() : null;
        String normalizedHandle = userService.getPublicUserProfileByHandle(handle, viewerId).getHandle();
        Specification<CheerPost> spec = authorHandleMatches(normalizedHandle)
                .and(visibleToViewer(me));
        Page<CheerPost> page = postRepo.findAll(spec, pageable);
        return buildPostSummaryPage(page, me);
    }

    private Page<CheerPost> findVisibleFeedPage(String normalizedTeamId, PostType postType, Pageable pageable, UserEntity me) {
        Specification<CheerPost> spec = notSimpleRepost()
                .and(teamMatches(normalizedTeamId))
                .and(postTypeMatches(postType))
                .and(visibleToViewer(me));

        if (usesCustomFeedSort(pageable)) {
            return postRepo.findAll(spec, pageable);
        }

        java.time.Instant cutoffDate = java.time.Instant.now().minus(3, java.time.temporal.ChronoUnit.DAYS);
        Pageable orderManagedPageable = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize());
        return postRepo.findAll(spec.and(defaultFeedOrder(cutoffDate)), orderManagedPageable);
    }

    private Specification<CheerPost> contentContains(String queryText) {
        return CheerFeedSpecificationBuilder.contentContains(queryText);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> getHotPosts(Pageable pageable, String algorithmRaw, UserEntity me) {
        long startedAtNanos = System.nanoTime();
        PopularFeedAlgorithm algorithm = PopularFeedAlgorithm.from(algorithmRaw);
        try {
            Page<PostSummaryRes> response = cheerHotPostService.getHotPosts(
                    pageable,
                    algorithm,
                    me,
                    new CheerHotPostService.HotFeedSupport() {
                        @Override
                        public List<CheerPost> filterVisiblePosts(List<CheerPost> posts, UserEntity viewer) {
                            return CheerFeedService.this.filterVisiblePosts(posts, viewer);
                        }

                        @Override
                        public List<PostSummaryRes> mapPostSummaries(List<CheerPost> posts, UserEntity viewer) {
                            return CheerFeedService.this.mapPostSummaries(posts, viewer);
                        }

                        @Override
                        public Set<Long> getExcludedUserIds(UserEntity viewer) {
                            return CheerFeedService.this.getExcludedUserIds(viewer);
                        }

                        @Override
                        public Map<Long, Integer> safeGetViewCounts(List<Long> postIds) {
                            return CheerFeedService.this.safeGetViewCounts(postIds);
                        }
                    });
            recordFeedRequest("hot", null, null, algorithm.name(), pageable, me, "success", startedAtNanos);
            return response;
        } catch (RuntimeException ex) {
            recordFeedRequest("hot", null, null, algorithm.name(), pageable, me, "failure", startedAtNanos);
            throw ex;
        }
    }

    // --- Helpers ---

    private Page<PostSummaryRes> buildPostSummaryPage(Page<CheerPost> page, UserEntity me) {
        if (!page.hasContent()) {
            return new PageImpl<>(Collections.emptyList(), page.getPageable(), page.getTotalElements());
        }
        List<PostSummaryRes> content = mapPostSummaries(page.getContent(), me);
        return new PageImpl<>(Objects.requireNonNull(content), page.getPageable(), page.getTotalElements());
    }

    private List<PostSummaryRes> mapPostSummaries(List<CheerPost> posts, UserEntity me) {
        List<CheerPost> mappedPosts = filterPostsWithAuthor(posts);
        if (mappedPosts.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> postIds = mappedPosts.stream().map(CheerPost::getId).toList();
        List<Long> repostOriginalIds = repostOriginalIds(mappedPosts);
        List<UserEntity> feedProfileAuthors = fallbackMapper.feedProfileAuthors(mappedPosts);
        Map<Long, LinkedContentRes> linkedContentByPostId = resolveLinkedContent(mappedPosts);

        // enrichment 병렬 실행. 인스턴스 전체 동시성은 bulkhead로 제한해 Redis/DB fan-out을 완화한다.
        CompletableFuture<Map<Long, List<String>>> imageFuture =
                supplyEnrichmentAsync(() -> getPostImageUrls(postIds), Collections.emptyMap());
        CompletableFuture<Map<Long, List<String>>> repostImageFuture = repostOriginalIds.isEmpty()
                ? CompletableFuture.completedFuture(Collections.emptyMap())
                : supplyEnrichmentAsync(() -> getPostImageUrls(repostOriginalIds), Collections.emptyMap());
        CompletableFuture<Map<Long, Integer>> viewCountFuture =
                supplyEnrichmentAsync(() -> getViewCounts(postIds), Collections.emptyMap());
        CompletableFuture<Map<Long, Integer>> bookmarkCountFuture =
                supplyEnrichmentAsync(() -> getBookmarkCountMap(postIds), Collections.emptyMap());
        CompletableFuture<Set<Long>> likedFuture = me != null
                ? supplyEnrichmentAsync(() -> getLikedPostIds(me, postIds), Collections.emptySet())
                : CompletableFuture.completedFuture(Collections.emptySet());
        CompletableFuture<Set<Long>> bookmarkedFuture = me != null
                ? supplyEnrichmentAsync(() -> getBookmarkedPostIds(me, postIds), Collections.emptySet())
                : CompletableFuture.completedFuture(Collections.emptySet());
        CompletableFuture<Set<Long>> repostedFuture = me != null
                ? supplyEnrichmentAsync(() -> getRepostedPostIds(me, postIds), Collections.emptySet())
                : CompletableFuture.completedFuture(Collections.emptySet());
        CompletableFuture<Map<Long, String>> feedProfileImageFuture = feedProfileAuthors.isEmpty()
                ? CompletableFuture.completedFuture(Collections.emptyMap())
                : supplyEnrichmentAsync(() -> fallbackMapper.resolveProfileImageUrls(feedProfileAuthors), Collections.emptyMap());

        CompletableFuture.allOf(
                imageFuture, repostImageFuture, viewCountFuture,
                bookmarkCountFuture, likedFuture, bookmarkedFuture, repostedFuture, feedProfileImageFuture
        ).join();

        Map<Long, List<String>> imageUrlsByPostId = imageFuture.join();
        Map<Long, List<String>> repostImageUrls = repostImageFuture.join();
        Map<Long, Integer> viewCountMap = viewCountFuture.join();
        Map<Long, Integer> bookmarkCountMap = bookmarkCountFuture.join();
        Set<Long> likedPostIds = likedFuture.join();
        Set<Long> bookmarkedPostIds = bookmarkedFuture.join();
        Set<Long> repostedPostIds = repostedFuture.join();
        Map<Long, String> feedProfileImageUrls = feedProfileImageFuture.join();

        return mappedPosts.stream()
                .map(post -> {
                    try {
                        boolean isOwner = me != null && permissionValidator.isOwnerOrAdmin(me, post.getAuthor());
                        List<String> imageUrls = imageUrlsByPostId.getOrDefault(post.getId(), Collections.emptyList());
                        return postDtoMapper.toPostSummaryRes(post, likedPostIds.contains(post.getId()),
                                bookmarkedPostIds.contains(post.getId()), isOwner,
                                repostedPostIds.contains(post.getId()),
                                bookmarkCountMap.getOrDefault(post.getId(), 0), imageUrls,
                                viewCountMap, Collections.emptyMap(), repostImageUrls, feedProfileImageUrls,
                                linkedContentByPostId);
                    } catch (Exception e) {
                        log.warn("Cheer feed summary enrichment failed for postId={}, fallback to minimal response",
                                post.getId(), e);
                        return fallbackMapper.summary(post, me,
                                likedPostIds.contains(post.getId()),
                                bookmarkedPostIds.contains(post.getId()),
                                repostedPostIds.contains(post.getId()),
                                bookmarkCountMap.getOrDefault(post.getId(), 0),
                                feedProfileImageUrls,
                                linkedContentByPostId);
                    }
                })
                .collect(Collectors.toList());
    }

    private Map<Long, LinkedContentRes> resolveLinkedContent(List<CheerPost> posts) {
        List<CheerPost> candidates = linkedResolutionCandidates(posts);
        boolean hasLinkedCandidate = candidates.stream().anyMatch(this::isLinkedPost);
        return hasLinkedCandidate ? linkedPostService.resolveForPosts(candidates) : Collections.emptyMap();
    }

    private List<CheerPost> linkedResolutionCandidates(List<CheerPost> posts) {
        if (posts == null || posts.isEmpty()) {
            return Collections.emptyList();
        }
        return java.util.stream.Stream.concat(
                        posts.stream(),
                        posts.stream()
                                .map(CheerPost::getRepostOf)
                                .filter(Objects::nonNull))
                .distinct()
                .toList();
    }

    private boolean isLinkedPost(CheerPost post) {
        return post.getPostType() == PostType.CHECKIN || post.getPostType() == PostType.RECRUITMENT;
    }

    private List<CheerPost> filterVisiblePosts(List<CheerPost> posts, UserEntity me) {
        if (posts == null || posts.isEmpty()) {
            return Collections.emptyList();
        }

        Long viewerId = me != null ? me.getId() : null;
        return filterPostsWithAuthor(posts).stream()
                .filter(post -> publicVisibilityVerifier.canAccess(post.getAuthor(), viewerId))
                .toList();
    }

    private List<CheerPost> filterPostsWithAuthor(List<CheerPost> posts) {
        if (posts == null || posts.isEmpty()) {
            return Collections.emptyList();
        }

        return posts.stream()
                .filter(post -> {
                    if (post.getAuthor() == null) {
                        log.warn("Skipping cheer post with missing author reference: postId={}", post.getId());
                        return false;
                    }
                    return true;
                })
                .toList();
    }

    private List<Long> repostOriginalIds(List<CheerPost> posts) {
        return posts.stream()
                .filter(CheerPost::isRepost)
                .map(CheerPost::getRepostOf)
                .filter(Objects::nonNull)
                .map(CheerPost::getId)
                .distinct()
                .toList();
    }

    private java.util.Set<Long> getExcludedUserIds(UserEntity me) {
        if (me == null)
            return java.util.Collections.emptySet();

        java.util.Set<Long> excluded = new java.util.HashSet<>();
        excluded.addAll(blockService.getBlockedIds(me.getId()));
        excluded.addAll(blockService.getBlockerIds(me.getId()));
        return excluded;
    }

    private Map<Long, List<String>> getPostImageUrls(List<Long> postIds) {
        if (postIds.isEmpty()) {
            return Collections.emptyMap();
        }
        return imageService.getPostImageUrlsByPostIds(postIds);
    }

    private Map<Long, Integer> getViewCounts(List<Long> postIds) {
        if (postIds.isEmpty()) {
            return Collections.emptyMap();
        }
        return redisPostService.getViewCounts(postIds);
    }

    private Map<Long, Integer> safeGetViewCounts(List<Long> postIds) {
        try {
            return getViewCounts(postIds);
        } catch (Exception e) {
            log.warn("Cheer feed view-count enrichment failed. postCount={}", postIds.size(), e);
            return Collections.emptyMap();
        }
    }

    private Map<Long, Integer> getBookmarkCountMap(List<Long> postIds) {
        if (postIds.isEmpty()) {
            return Collections.emptyMap();
        }
        return interactionService.getBookmarkCountMap(postIds);
    }

    private Set<Long> getLikedPostIds(UserEntity me, List<Long> postIds) {
        return interactionService.getLikedPostIds(me.getId(), postIds);
    }

    private Set<Long> getBookmarkedPostIds(UserEntity me, List<Long> postIds) {
        return interactionService.getBookmarkedPostIds(me.getId(), postIds);
    }

    private Set<Long> getRepostedPostIds(UserEntity me, List<Long> postIds) {
        return interactionService.getRepostedPostIds(me.getId(), postIds);
    }
}
