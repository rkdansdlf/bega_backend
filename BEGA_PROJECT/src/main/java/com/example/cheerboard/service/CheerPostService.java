package com.example.cheerboard.service;

import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.PostType;
import com.example.cheerboard.dto.CreatePostReq;
import com.example.cheerboard.dto.PostDetailRes;
import com.example.cheerboard.dto.QuoteRepostReq;
import com.example.cheerboard.dto.RepostToggleResponse;
import com.example.cheerboard.dto.UpdatePostReq;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.repo.CheerPostRepostRepo;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.dto.PostImageDto;
import com.example.cheerboard.storage.entity.PostImage;
import com.example.cheerboard.storage.repository.PostImageRepository;
import com.example.cheerboard.storage.service.ImageService;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.BlockService;
import com.example.auth.service.FollowService;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.service.AIModerationService;
import com.example.kbo.repository.TeamRepository;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaDomain;
import com.example.media.service.MediaLinkService;
import com.example.media.service.CheerMediaPurgeReservation;
import com.example.notification.service.NotificationService;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.util.HtmlUtils;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

import static com.example.cheerboard.service.CheerServiceConstants.GLOBAL_TEAM_ID;

@Slf4j
@Service
public class CheerPostService {

    private final CheerPostRepo postRepo;
    private final CheerPostRepostRepo repostRepo;
    private final TeamRepository teamRepo;
    private final UserRepository userRepo;
    private final NotificationService notificationService;
    private final ImageService imageService;
    private final PostImageRepository postImageRepository;
    private final FollowService followService;
    private final BlockService blockService;
    private final PermissionValidator permissionValidator;
    private final PostDtoMapper postDtoMapper;
    private final AIModerationService moderationService;
    private final RedisPostService redisPostService;
    private final PopularFeedScoringService popularFeedScoringService;
    private final EntityManager entityManager;
    private final MediaLinkService mediaLinkService;
    private final StorageConfig storageConfig;
    private final CheerLinkedPostService linkedPostService;
    private final CheerPostTransactionBoundary transactionBoundary;
    private final CheerMediaPurgeReservation mediaPurgeReservation;
    private final CheerPostDeletionService deletionService;
    private final CheerPostRepostService repostService;

    public CheerPostService(
            CheerPostRepo postRepo,
            CheerPostRepostRepo repostRepo,
            TeamRepository teamRepo,
            UserRepository userRepo,
            NotificationService notificationService,
            ImageService imageService,
            PostImageRepository postImageRepository,
            FollowService followService,
            BlockService blockService,
            PermissionValidator permissionValidator,
            PostDtoMapper postDtoMapper,
            AIModerationService moderationService,
            RedisPostService redisPostService,
            PopularFeedScoringService popularFeedScoringService,
            EntityManager entityManager,
            MediaLinkService mediaLinkService,
            StorageConfig storageConfig,
            CheerLinkedPostService linkedPostService,
            CheerPostTransactionBoundary transactionBoundary,
            CheerMediaPurgeReservation mediaPurgeReservation) {
        this(
                postRepo,
                repostRepo,
                teamRepo,
                userRepo,
                notificationService,
                imageService,
                postImageRepository,
                followService,
                blockService,
                permissionValidator,
                postDtoMapper,
                moderationService,
                redisPostService,
                popularFeedScoringService,
                entityManager,
                mediaLinkService,
                storageConfig,
                linkedPostService,
                transactionBoundary,
                mediaPurgeReservation,
                null,
                null);
    }

    @Autowired
    public CheerPostService(
            CheerPostRepo postRepo,
            CheerPostRepostRepo repostRepo,
            TeamRepository teamRepo,
            UserRepository userRepo,
            NotificationService notificationService,
            ImageService imageService,
            PostImageRepository postImageRepository,
            FollowService followService,
            BlockService blockService,
            PermissionValidator permissionValidator,
            PostDtoMapper postDtoMapper,
            AIModerationService moderationService,
            RedisPostService redisPostService,
            PopularFeedScoringService popularFeedScoringService,
            EntityManager entityManager,
            MediaLinkService mediaLinkService,
            StorageConfig storageConfig,
            CheerLinkedPostService linkedPostService,
            CheerPostTransactionBoundary transactionBoundary,
            CheerMediaPurgeReservation mediaPurgeReservation,
            CheerPostDeletionService deletionService,
            CheerPostRepostService repostService) {
        this.postRepo = postRepo;
        this.repostRepo = repostRepo;
        this.teamRepo = teamRepo;
        this.userRepo = userRepo;
        this.notificationService = notificationService;
        this.imageService = imageService;
        this.postImageRepository = postImageRepository;
        this.followService = followService;
        this.blockService = blockService;
        this.permissionValidator = permissionValidator;
        this.postDtoMapper = postDtoMapper;
        this.moderationService = moderationService;
        this.redisPostService = redisPostService;
        this.popularFeedScoringService = popularFeedScoringService;
        this.entityManager = entityManager;
        this.mediaLinkService = mediaLinkService;
        this.storageConfig = storageConfig;
        this.linkedPostService = linkedPostService;
        this.transactionBoundary = transactionBoundary;
        this.mediaPurgeReservation = mediaPurgeReservation;
        this.deletionService = deletionService != null
                ? deletionService
                : new CheerPostDeletionService(
                        postRepo,
                        repostRepo,
                        userRepo,
                        imageService,
                        postImageRepository,
                        permissionValidator,
                        redisPostService,
                        mediaLinkService,
                        transactionBoundary,
                        mediaPurgeReservation);
        this.repostService = repostService != null
                ? repostService
                : new CheerPostRepostService(
                        postRepo,
                        repostRepo,
                        userRepo,
                        notificationService,
                        blockService,
                        moderationService,
                        entityManager,
                        transactionBoundary,
                        this.deletionService);
    }

    @Transactional
    public CheerPostCreationOutcome createPost(CreatePostReq req, UserEntity me) {
        String normalizedTeamId = TeamCodeNormalizer.normalize(req.teamId());
        log.debug("createPost - requested authorId={} normalizedTeamId={}", me != null ? me.getId() : null,
                normalizedTeamId);

        UserEntity author = CheerAuthorWriteGuard.resolveWriteAuthor(me, userRepo, entityManager);
        // 저장 직전 재검증(토큰/계정 상태 동기화 갱신)
        author = CheerAuthorWriteGuard.ensureAuthorRecordStillExists(author, userRepo);

        PostType postType = determinePostType(req, author);
        CheerLinkedPostService.ValidatedTarget validatedTarget =
                linkedPostService.validateCreate(postType, req, author);
        if (postType == PostType.CHECKIN || postType == PostType.RECRUITMENT) {
            Optional<CheerPost> existing = linkedPostService.findActivePost(validatedTarget);
            if (existing.isPresent()) {
                return new CheerPostCreationOutcome(existing.get(), false);
            }
        }

        String normalizedContent = sanitizeRequiredPostContent(req.content());

        // AI Moderation 체크
        AIModerationService.ModerationResult modResult = moderationService.checkContent(req.content());
        if (!modResult.isAllowed()) {
            log.warn("Post moderation blocked on create. source={}, riskLevel={}, category={}, reason={}",
                    modResult.decisionSource(), modResult.riskLevel(), modResult.category(), modResult.reason());
            throw new IllegalArgumentException("부적절한 내용이 포함되어 게시글을 작성할 수 없습니다.");
        }

        String normalizedSourceUrl = validateSharePolicy(
                req.shareMode(),
                req.content(),
                req.sourceUrl(),
                req.sourceLicense());
        flagPotentialSourceSpam(author.getId(), normalizedSourceUrl);

        permissionValidator.validateTeamAccess(author, normalizedTeamId, "게시글 작성");

        CheerPost post = buildNewPost(
                req, author, postType, validatedTarget, normalizedTeamId, normalizedContent, normalizedSourceUrl);
        CheerPost savedPost = postRepo.saveAndFlush(Objects.requireNonNull(post));

        syncManagedPostImages(savedPost, author.getId(), req.images());

        // 팔로워들에게 새 글 알림 (notify_new_posts=true 인 팔로워에게만)
        sendNewPostNotificationToFollowers(savedPost, author);

        return new CheerPostCreationOutcome(savedPost, true);
    }

    @Transactional
    public PostDetailRes updatePost(Long id, UpdatePostReq req, UserEntity me) {
        UserEntity author = CheerAuthorWriteGuard.resolveWriteAuthor(me, userRepo, entityManager);
        CheerPost post = findPostById(id);
        permissionValidator.validateOwnerOrAdmin(author, post.getAuthor(), "게시글 수정");
        String normalizedContent = sanitizeRequiredPostContent(req.content());

        // AI Moderation 체크
        AIModerationService.ModerationResult modResult = moderationService.checkContent(req.content());
        if (!modResult.isAllowed()) {
            log.warn("Post moderation blocked on update. source={}, riskLevel={}, category={}, reason={}",
                    modResult.decisionSource(), modResult.riskLevel(), modResult.category(), modResult.reason());
            throw new IllegalArgumentException("부적절한 내용이 포함되어 게시글을 수정할 수 없습니다.");
        }
        String normalizedSourceUrl = validateSharePolicy(
                req.shareMode(),
                req.content(),
                req.sourceUrl(),
                req.sourceLicense());
        updatePostContent(post, req, normalizedContent, normalizedSourceUrl);

        // and let the Facade handle response construction with user interaction states.
        // However, to keep it simple and match the signature return type:

        // Use default false for interactions, Facade can override or we fetch here.
        // Ideally Facade should call this, get the updated post, and then build the
        // response.
        // But let's follow the implementation plan where this service handles the
        // logic.

        // We will return a DTO assuming no interaction changes during update.
        // But verifying interactions requires Repo access which we don't have (LikeRepo
        // is in InteractionService).
        // For now, let's return a DTO with "false" for interactions and let the Facade
        // enrich it if necessary,
        // or better, change the return type to CheerPost and let Facade map it.
        // The plan says "CheerPostService... Core Post CRUD...".
        // Let's modify the signature to return PostDetailRes to match usage, but we
        // might need to inject LikeRepo?
        // No, we want to separate concerns.
        // Strategy: Return PostDetailRes with known info. The update endpoint usually
        // just needs the updated content.
        // Actually, the original code did:
        // boolean liked = isPostLikedByUser(id, me.getId()); ...

        // To avoid circular dependency or tight coupling, lets inject the Repos here
        // too?
        // Or better: Change the return type to `CheerPost` and let the Facade handle
        // the DTO conversion.
        // But wait, `createPost` returns `PostDetailRes` using locally available info
        // (new post = no likes).
        // `updatePost` needs existing state.

        // Let's look at `CheerService` again. `updatePost` calls `toPostDetailRes`.
        // If I move `updatePost` here, I need to know if the user liked/bookmarked it
        // to return the same format response.
        // If `CheerInteractionService` holds the LikeRepo, `CheerPostService` shouldn't
        // access it directly ideally.
        // Maybe `CheerPostService` should just perform the update and return the
        // `CheerPost`.
        // The Facade then calls `postDtoMapper.toPostDetailRes(post, isLiked,
        // isBookmarked...)`.

        // Decision: `createPost`, `updatePost` will return `CheerPost`. Facade handles
        // DTO conversion.
        // This is cleaner.

        return Objects.requireNonNull(postDtoMapper.toNewPostDetailRes(post, me)); // Fallback for now, Facade will
                                                                                   // reconstruct if needed.
    }

    // Changing return type to CheerPost to allow Facade to enrich with interaction
    // data
    @Transactional
    public CheerPost updatePostEntity(Long id, UpdatePostReq req, UserEntity me) {
        UserEntity author = CheerAuthorWriteGuard.resolveWriteAuthor(me, userRepo, entityManager);
        CheerPost post = findPostByIdForWrite(id);
        permissionValidator.validateOwnerOrAdmin(author, post.getAuthor(), "게시글 수정");
        String normalizedContent = sanitizeRequiredPostContent(req.content());

        AIModerationService.ModerationResult modResult = moderationService.checkContent(req.content());
        if (!modResult.isAllowed()) {
            log.warn("Post moderation blocked on update entity. source={}, riskLevel={}, category={}, reason={}",
                    modResult.decisionSource(), modResult.riskLevel(), modResult.category(), modResult.reason());
            throw new IllegalArgumentException("부적절한 내용이 포함되어 게시글을 수정할 수 없습니다.");
        }

        boolean linkedPost = isLinkedPost(post);
        if (linkedPost) {
            validateLinkedPostAttributionUpdate(req);
        }

        CheerPost.ShareMode shareModeForValidation = req.shareMode() != null ? req.shareMode() : post.getShareMode();
        String normalizedSourceUrl = linkedPost
                ? null
                : validateSharePolicy(
                        shareModeForValidation,
                        req.content(),
                        req.sourceUrl() != null ? req.sourceUrl() : post.getSourceUrl(),
                        req.sourceLicense() != null ? req.sourceLicense() : post.getSourceLicense());

        updatePostContent(post, req, normalizedContent, normalizedSourceUrl);
        if (linkedPost) {
            enforceLinkedPostAttribution(post);
        }
        if (req.images() != null) {
            syncManagedPostImages(post, author.getId(), req.images());
        }
        return Objects.requireNonNull(post);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deletePost(Long id, UserEntity me) {
        deletionService.deletePost(id, me, this::updateHotScore);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deletePostByAdmin(Long id, Consumer<CheerPost> auditAction) {
        deletionService.deletePostByAdmin(id, auditAction, this::updateHotScore);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean cleanupSoftDeletedPost(Long postId) {
        return deletionService.cleanupSoftDeletedPost(postId);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RepostToggleResponse toggleRepost(Long postId, UserEntity me) {
        return repostService.toggleRepost(postId, me, this::updateHotScore);
    }

    @Transactional
    public CheerPost createQuoteRepost(Long originalPostId, QuoteRepostReq req, UserEntity me) {
        return repostService.createQuoteRepost(originalPostId, req, me, this::sanitizePostContent, this::updateHotScore);
    }

    @Transactional
    public RepostToggleResponse cancelRepost(Long repostId, UserEntity me) {
        return repostService.cancelRepost(repostId, me, this::updateHotScore);
    }

    @Transactional
    public List<PostImageDto> uploadImages(Long postId, List<MultipartFile> files) {
        return imageService.uploadPostImages(postId, files);
    }

    public List<PostImageDto> getPostImages(Long postId) {
        return imageService.listPostImages(postId);
    }

    public CheerPost findPostById(Long postId) {
        return postRepo.findById(Objects.requireNonNull(postId))
                .orElseThrow(() -> new java.util.NoSuchElementException("게시글을 찾을 수 없습니다: " + postId));
    }

    private CheerPost findPostByIdForWrite(Long postId) {
        return postRepo.findByIdForWrite(Objects.requireNonNull(postId))
                .orElseThrow(() -> new java.util.NoSuchElementException("게시글을 찾을 수 없습니다: " + postId));
    }

    private PostType determinePostType(CreatePostReq req, UserEntity user) {
        String requestedType = req.postType();
        if (requestedType == null || requestedType.isBlank() || "NORMAL".equals(requestedType)) {
            return PostType.NORMAL;
        }
        return switch (requestedType) {
            case "NOTICE" -> user != null && "ROLE_ADMIN".equals(user.getRole())
                    ? PostType.NOTICE
                    : PostType.NORMAL;
            case "CHECKIN" -> PostType.CHECKIN;
            case "RECRUITMENT" -> PostType.RECRUITMENT;
            default -> throw new BadRequestBusinessException(
                    "INVALID_LINKED_POST_REQUEST", "연결 게시글 요청이 올바르지 않습니다.");
        };
    }

    private CheerPost buildNewPost(
            CreatePostReq req,
            UserEntity author,
            PostType postType,
            CheerLinkedPostService.ValidatedTarget validatedTarget,
            String normalizedTeamId,
            String normalizedContent,
            String normalizedSourceUrl) {
        final String finalTeamId;
        String requestTeamId = normalizedTeamId;

        if (postType == PostType.NOTICE && (requestTeamId == null || requestTeamId.isBlank())) {
            finalTeamId = GLOBAL_TEAM_ID;
        } else {
            finalTeamId = requestTeamId;
        }

        var team = teamRepo.findById(Objects.requireNonNull(finalTeamId))
                .orElseThrow(() -> new java.util.NoSuchElementException("팀을 찾을 수 없습니다: " + finalTeamId));

        return CheerPost.builder()
                .author(author)
                .team(team)
                .shareMode(resolveShareMode(req.shareMode(), null))
                .sourceUrl(normalizedSourceUrl)
                .sourceTitle(req.sourceTitle())
                .sourceAuthor(req.sourceAuthor())
                .sourceLicense(req.sourceLicense())
                .sourceLicenseUrl(req.sourceLicenseUrl())
                .sourceChangedNote(req.sourceChangedNote())
                .sourceSnapshotType(req.sourceSnapshotType())
                .content(normalizedContent)
                .postType(postType)
                .diaryId(validatedTarget.diaryId())
                .partyId(validatedTarget.partyId())
                .build();
    }

    private void updatePostContent(
            CheerPost post,
            UpdatePostReq req,
            String normalizedContent,
            String normalizedSourceUrl) {
        post.setContent(normalizedContent);
        if (req.shareMode() != null || hasAnySourceMeta(req)) {
            CheerPost.ShareMode nextMode = req.shareMode() != null
                    ? resolveShareMode(req.shareMode(), post.getRepostType())
                    : post.getShareMode();
            post.setShareMode(nextMode);
            post.setSourceUrl(normalizedSourceUrl);
            post.setSourceTitle(req.sourceTitle());
            post.setSourceAuthor(req.sourceAuthor());
            post.setSourceLicense(req.sourceLicense());
            post.setSourceLicenseUrl(req.sourceLicenseUrl());
            post.setSourceChangedNote(req.sourceChangedNote());
            post.setSourceSnapshotType(req.sourceSnapshotType());
        }
        // UpdatedAt is handled by Auditing or we set it if manually needed?
        // Usually @LastModifiedDate handles it. CheerService didn't seem to set it
        // manually.
        // But if needed:
        // post.setUpdatedAt(LocalDateTime.now());
    }

    private String sanitizePostContent(String content) {
        if (content == null || content.isBlank())
            return "";
        return HtmlUtils.htmlEscape(content);
    }

    private String sanitizeRequiredPostContent(String content) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("내용은 필수입니다.");
        }
        return sanitizePostContent(content);
    }

    private CheerPost.ShareMode resolveShareMode(CheerPost.ShareMode requested, CheerPost.RepostType repostType) {
        if (repostType == CheerPost.RepostType.QUOTE) {
            return CheerPost.ShareMode.INTERNAL_QUOTE;
        }
        if (requested == null) {
            return CheerPost.ShareMode.INTERNAL_REPOST;
        }
        return requested;
    }

    private boolean hasAnySourceMeta(UpdatePostReq req) {
        return req.sourceUrl() != null
                || req.sourceTitle() != null
                || req.sourceAuthor() != null
                || req.sourceLicense() != null
                || req.sourceLicenseUrl() != null
                || req.sourceChangedNote() != null
                || req.sourceSnapshotType() != null;
    }

    private boolean isLinkedPost(CheerPost post) {
        return post.getPostType() == PostType.CHECKIN || post.getPostType() == PostType.RECRUITMENT;
    }

    private void validateLinkedPostAttributionUpdate(UpdatePostReq req) {
        boolean invalidShareMode = req.shareMode() != null
                && req.shareMode() != CheerPost.ShareMode.INTERNAL_REPOST;
        if (invalidShareMode || hasAnySourceMeta(req)) {
            throw new BadRequestBusinessException(
                    "LINKED_POST_ATTRIBUTION_IMMUTABLE",
                    "연결 게시글의 공유 방식과 출처 정보는 변경할 수 없습니다.");
        }
    }

    private void enforceLinkedPostAttribution(CheerPost post) {
        post.setShareMode(CheerPost.ShareMode.INTERNAL_REPOST);
        post.setSourceUrl(null);
        post.setSourceTitle(null);
        post.setSourceAuthor(null);
        post.setSourceLicense(null);
        post.setSourceLicenseUrl(null);
        post.setSourceChangedNote(null);
        post.setSourceSnapshotType(null);
    }

    private void syncManagedPostImages(CheerPost post, Long userId, List<String> requestedImages) {
        List<String> desiredPaths = requestedImages == null
                ? List.of()
                : requestedImages.stream()
                        .filter(path -> path != null && !path.isBlank())
                        .map(String::strip)
                        .distinct()
                        .toList();
        if (desiredPaths.size() > storageConfig.getMaxImagesPerPost()) {
            throw new IllegalArgumentException(
                    String.format("이미지는 최대 %d개까지 업로드 가능합니다.", storageConfig.getMaxImagesPerPost()));
        }

        mediaLinkService.resolveReadyAssets(userId, MediaDomain.CHEER, desiredPaths);

        List<PostImage> existingImages = postImageRepository.findByPostIdOrderByCreatedAtAsc(post.getId());
        Map<String, PostImage> existingByPath = new LinkedHashMap<>();
        for (PostImage existingImage : existingImages) {
            existingByPath.put(existingImage.getStoragePath(), existingImage);
        }

        for (PostImage existingImage : existingImages) {
            if (!desiredPaths.contains(existingImage.getStoragePath())) {
                postImageRepository.delete(existingImage);
            }
        }

        for (String desiredPath : desiredPaths) {
            if (existingByPath.containsKey(desiredPath)) {
                continue;
            }

            if (!MediaDomain.CHEER.isManagedPath(desiredPath)) {
                throw new IllegalArgumentException("이미지 업로드를 다시 완료한 뒤 저장해주세요.");
            }

            MediaAsset asset = mediaLinkService.findReadyAsset(desiredPath)
                    .orElseThrow(() -> new IllegalArgumentException("이미지 업로드를 다시 완료한 뒤 저장해주세요."));
            postImageRepository.save(PostImage.builder()
                    .post(post)
                    .storagePath(desiredPath)
                    .mimeType(asset.getStoredContentType() != null ? asset.getStoredContentType() : asset.getDeclaredContentType())
                    .bytes(asset.getStoredBytes() != null ? asset.getStoredBytes() : asset.getDeclaredBytes())
                    .isThumbnail(false)
                    .build());
        }

        mediaLinkService.syncCheerLinks(post.getId(), userId, desiredPaths);
    }

    private String validateSharePolicy(
            CheerPost.ShareMode mode,
            String content,
            String sourceUrl,
            String sourceLicense) {
        CheerPost.ShareMode effectiveMode = mode != null ? mode : CheerPost.ShareMode.INTERNAL_REPOST;
        String normalizedSourceUrl = normalizeSourceUrl(sourceUrl);
        EnumSet<CheerPost.ShareMode> externalModes = EnumSet.of(
                CheerPost.ShareMode.EXTERNAL_LINK,
                CheerPost.ShareMode.EXTERNAL_COPY,
                CheerPost.ShareMode.EXTERNAL_EMBED,
                CheerPost.ShareMode.EXTERNAL_SUMMARY);

        if (!externalModes.contains(effectiveMode)) {
            return normalizedSourceUrl;
        }

        if (normalizedSourceUrl == null) {
            throw new IllegalArgumentException("외부 콘텐츠 공유 시 출처 URL은 필수입니다.");
        }

        if (effectiveMode == CheerPost.ShareMode.EXTERNAL_COPY) {
            if (sourceLicense == null || sourceLicense.isBlank()) {
                throw new IllegalArgumentException("EXTERNAL_COPY 모드는 라이선스 정보가 필요합니다.");
            }

            String normalized = sanitizePostContent(content);
            if (normalized.length() > 2000) {
                throw new IllegalArgumentException("EXTERNAL_COPY 모드의 본문은 2000자 이하로 제한됩니다.");
            }
        }

        return normalizedSourceUrl;
    }

    private String normalizeSourceUrl(String sourceUrl) {
        if (sourceUrl == null || sourceUrl.isBlank()) {
            return null;
        }

        String trimmed = sourceUrl.strip();
        try {
            URI uri = new URI(trimmed).normalize();
            String scheme = uri.getScheme();
            if (scheme == null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null
                    || uri.getHost().isBlank()) {
                throw new IllegalArgumentException("출처 URL은 http/https 형식만 허용됩니다.");
            }
            return uri.toString();
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("출처 URL 형식이 올바르지 않습니다.", ex);
        }
    }

    private void flagPotentialSourceSpam(Long authorId, String sourceUrl) {
        if (authorId == null || sourceUrl == null || sourceUrl.isBlank()) {
            return;
        }
        long count = postRepo.countByAuthor_IdAndSourceUrlAndCreatedAtAfter(
                authorId,
                sourceUrl,
                java.time.Instant.now().minusSeconds(24 * 60 * 60));
        if (count >= 3) {
            log.warn("Potential duplicate external repost spam. authorId={}, count24h={}",
                    authorId, count);
        }
    }

    private void sendNewPostNotificationToFollowers(CheerPost post, UserEntity author) {
        try {
            List<Long> notifyUserIds = followService.getFollowersWithNotifyEnabled(author.getId());
            if (notifyUserIds.isEmpty())
                return;

            String authorName = author.getName() != null && !author.getName().isBlank() ? author.getName()
                    : author.getHandle();

            for (Long userId : notifyUserIds) {
                try {
                    notificationService.createNotification(
                            userId,
                            com.example.notification.entity.Notification.NotificationType.FOLLOWING_NEW_POST,
                            "새 게시글",
                            authorName + "님이 새 게시글을 작성했습니다.",
                            post.getId());
                } catch (Exception e) {
                    log.warn("팔로워 알림 전송 실패: userId={}, postId={}, error={}", userId, post.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("팔로워 알림 전송 중 오류: postId={}, error={}", post.getId(), e.getMessage());
        }
    }

    public void updateHotScore(CheerPost post) {
        Integer redisViewCount = redisPostService.getViewCount(post.getId());
        int combinedViews = post.getViews() + (redisViewCount != null ? redisViewCount : 0);
        java.time.Instant now = java.time.Instant.now();
        double baseScore = popularFeedScoringService.calculateGlobalHotBaseScore(post, combinedViews, now);
        boolean hotEligible = popularFeedScoringService.isHotEligible(baseScore);

        redisPostService.cacheHotStatus(post.getId(), hotEligible);
        if (!hotEligible) {
            redisPostService.removeFromHotList(post.getId());
            return;
        }

        double timeDecayScore = popularFeedScoringService.calculateTimeDecayScore(post, combinedViews, now);
        double engagementRateScore = popularFeedScoringService.calculateEngagementRateScore(post, combinedViews);

        redisPostService.updateHotScore(post.getId(), timeDecayScore,
                com.example.cheerboard.service.PopularFeedAlgorithm.TIME_DECAY);
        redisPostService.updateHotScore(post.getId(), engagementRateScore,
                com.example.cheerboard.service.PopularFeedAlgorithm.ENGAGEMENT_RATE);
    }

    public void updateHotScoreForSync(CheerPost post) {
        int combinedViews = post.getViews() + redisPostService.getViewCountForSync(post.getId()).orElse(0);
        java.time.Instant now = java.time.Instant.now();
        double baseScore = popularFeedScoringService.calculateGlobalHotBaseScore(post, combinedViews, now);
        boolean hotEligible = popularFeedScoringService.isHotEligible(baseScore);

        redisPostService.cacheHotStatusForSync(post.getId(), hotEligible);
        if (!hotEligible) {
            redisPostService.removeFromHotListForSync(post.getId());
            return;
        }

        double timeDecayScore = popularFeedScoringService.calculateTimeDecayScore(post, combinedViews, now);
        double engagementRateScore = popularFeedScoringService.calculateEngagementRateScore(post, combinedViews);

        redisPostService.updateHotScoreForSync(post.getId(), timeDecayScore,
                com.example.cheerboard.service.PopularFeedAlgorithm.TIME_DECAY);
        redisPostService.updateHotScoreForSync(post.getId(), engagementRateScore,
                com.example.cheerboard.service.PopularFeedAlgorithm.ENGAGEMENT_RATE);
    }
}
