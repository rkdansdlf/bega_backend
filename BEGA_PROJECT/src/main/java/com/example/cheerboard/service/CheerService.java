package com.example.cheerboard.service;

import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.function.Supplier;
import com.example.common.service.AIModerationService;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.dto.BookmarkResponse;
import com.example.cheerboard.dto.CommentRes;
import com.example.cheerboard.dto.CreateCommentReq;
import com.example.cheerboard.dto.CreatePostReq;
import com.example.cheerboard.dto.LikeToggleResponse;
import com.example.cheerboard.dto.PostChangesResponse;
import com.example.cheerboard.dto.PostDetailRes;
import com.example.cheerboard.dto.PostLightweightSummaryRes;
import com.example.cheerboard.dto.PostSummaryRes;
import com.example.cheerboard.dto.QuoteRepostReq;
import com.example.cheerboard.dto.ReportCaseRes;
import com.example.cheerboard.dto.ReportRequest;
import com.example.cheerboard.dto.RepostToggleResponse;
import com.example.cheerboard.dto.UpdatePostReq;
import com.example.cheerboard.dto.LinkedPostLookupRes;
import com.example.cheerboard.dto.LinkedContentRes;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.storage.dto.PostImageDto;
import com.example.auth.entity.UserEntity;
import com.example.auth.service.PublicVisibilityVerifier;
import com.example.cheerboard.config.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/**
 * CheerService Core Facade
 * - Delegates actual business logic to specialized services
 * - Maintains backward compatibility for Controller layer
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CheerService {

    private final CheerPostService postService;
    private final CheerInteractionService interactionService;
    private final CheerFeedService feedService;
    private final CheerCommentService commentService;

    // Components retained for orchestration
    private final CurrentUser current;
    private final PostDtoMapper postDtoMapper;
    private final RedisPostService redisPostService;
    private final PublicVisibilityVerifier publicVisibilityVerifier;
    private final PermissionValidator permissionValidator;
    private final CheerLinkedPostService linkedPostService;
    private final CheerPostRepo postRepo;
    private final AIModerationService moderationService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    // --- Feed Operations ---

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> list(String teamId, String postTypeStr, Pageable pageable) {
        UserEntity me = current.getOrNull();
        return feedService.list(teamId, postTypeStr, pageable, me);
    }

    @Transactional(readOnly = true)
    public Page<PostLightweightSummaryRes> listLightweight(String teamId, String postTypeStr, Pageable pageable) {
        UserEntity me = current.getOrNull();
        return feedService.listLightweight(teamId, postTypeStr, pageable, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> search(String q, String teamId, Pageable pageable) {
        UserEntity me = current.getOrNull();
        return feedService.search(q, teamId, pageable, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> getHotPosts(Pageable pageable) {
        return getHotPosts(pageable, PopularFeedAlgorithm.HYBRID.name());
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> getHotPosts(Pageable pageable, String algorithmRaw) {
        UserEntity me = current.getOrNull();
        return feedService.getHotPosts(pageable, algorithmRaw, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> getHotPostsPublic(Pageable pageable, String algorithmRaw) {
        return feedService.getHotPosts(pageable, algorithmRaw, null);
    }

    @Transactional(readOnly = true)
    public PostChangesResponse checkPostChanges(Long sinceId, String teamId) {
        UserEntity me = current.getOrNull();
        return feedService.checkPostChanges(sinceId, teamId, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> listFollowingPosts(Pageable pageable) {
        UserEntity me = current.get(); // Throws exception if not logged in (handled mostly by PreAuthorize)
        return feedService.listFollowingPosts(pageable, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> listMyPosts(Pageable pageable) {
        UserEntity me = current.get();
        return feedService.listMyPosts(pageable, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> listByUserHandle(String handle, Pageable pageable) {
        UserEntity me = current.getOrNull();
        return feedService.listByUserHandle(handle, pageable, me);
    }

    @Transactional(readOnly = true)
    public Page<PostSummaryRes> getBookmarkedPosts(Pageable pageable) {
        UserEntity me = current.get();
        return feedService.getBookmarkedPosts(pageable, me);
    }

    // --- Post CRUD ---

    public CheerPostCreationResult createPost(CreatePostReq req) {
        UserEntity me = current.get();
        AIModerationService.ModerationResult moderation = moderationService.checkContent(req.content());
        try {
            CheerPostCreationOutcome outcome = postService.createPost(req, me, moderation);
            return toCreationResult(outcome.post(), me, outcome.created());
        } catch (DataIntegrityViolationException exception) {
            CheerPost winner = reloadActiveLinkedPost(req, exception);
            if (winner == null) {
                throw exception;
            }
            return toCreationResult(winner, me, false);
        }
    }

    @Transactional(readOnly = true)
    public LinkedPostLookupRes lookupLinkedPost(Long diaryId, Long partyId) {
        return linkedPostService.lookup(diaryId, partyId, current.get());
    }

    public PostDetailRes updatePost(Long id, UpdatePostReq req) {
        UserEntity me = current.get();
        AIModerationService.ModerationResult moderation = moderationService.checkContent(req.content());
        return inTransaction(() -> {
            CheerPost post = postService.updatePostEntity(id, req, me, moderation);
            // Reconstruct DTO with interaction status
            return reconstructPostDetailRes(post, me);
        });
    }

    @Transactional
    public void deletePost(Long id) {
        UserEntity me = current.get();
        postService.deletePost(id, me);
    }

    @Transactional
    public PostDetailRes get(Long id) {
        UserEntity me = current.getOrNull();
        CheerPost post = postService.findPostById(id);
        Long viewerId = me != null ? me.getId() : null;

        publicVisibilityVerifier.validate(post.getAuthor(), viewerId, "게시글");

        // Increase view count
        if (me == null || !post.getAuthor().getId().equals(me.getId())) {
            redisPostService.incrementViewCount(id, me != null ? me.getId() : null);
        }

        return reconstructPostDetailRes(post, me);
    }

    // --- Interactions ---

    @Transactional
    public LikeToggleResponse toggleLike(Long id) {
        UserEntity me = current.get();
        return interactionService.toggleLike(id, me);
    }

    @Transactional
    public BookmarkResponse toggleBookmark(Long id) {
        UserEntity me = current.get();
        return interactionService.toggleBookmark(id, me);
    }

    @Transactional
    public RepostToggleResponse toggleRepost(Long id) {
        UserEntity me = current.get();
        return postService.toggleRepost(id, me);
    }

    @Transactional
    public RepostToggleResponse cancelRepost(Long id) {
        UserEntity me = current.get();
        return postService.cancelRepost(id, me);
    }

    public PostDetailRes createQuoteRepost(Long originalPostId, QuoteRepostReq req) {
        UserEntity me = current.get();
        AIModerationService.ModerationResult moderation = moderationService.checkContent(req.content());
        return inTransaction(() -> {
            CheerPost quoteRepost = postService.createQuoteRepost(originalPostId, req, me, moderation);
            Map<Long, LinkedContentRes> linkedContentByPostId = resolveLinkedContent(quoteRepost);
            return linkedContentByPostId.isEmpty()
                    ? postDtoMapper.toNewPostDetailRes(quoteRepost, me)
                    : postDtoMapper.toNewPostDetailRes(quoteRepost, me, linkedContentByPostId);
        });
    }

    @Transactional
    public ReportCaseRes reportPost(Long postId, ReportRequest req) {
        UserEntity me = current.get();
        return interactionService.reportPost(postId, req, me);
    }

    // --- Comments ---

    @Transactional(readOnly = true)
    public Page<CommentRes> listComments(Long postId, Pageable pageable) {
        UserEntity me = current.getOrNull();
        return commentService.listComments(postId, pageable, me);
    }

    public CommentRes addComment(Long postId, CreateCommentReq req) {
        UserEntity me = current.get();
        AIModerationService.ModerationResult moderation = moderationService.checkContent(req.content());
        return inTransaction(() -> commentService.addComment(postId, req, me, moderation));
    }

    public CommentRes addReply(Long postId, Long parentCommentId, CreateCommentReq req) {
        UserEntity me = current.get();
        AIModerationService.ModerationResult moderation = moderationService.checkContent(req.content());
        return inTransaction(() -> commentService.addReply(postId, parentCommentId, req, me, moderation));
    }

    @Transactional
    public void deleteComment(Long commentId) {
        UserEntity me = current.get();
        commentService.deleteComment(commentId, me);
    }

    @Transactional
    public LikeToggleResponse toggleCommentLike(Long commentId) {
        UserEntity me = current.get();
        return interactionService.toggleCommentLike(commentId, me);
    }

    // --- Image ---

    @Transactional
    public List<PostImageDto> uploadImages(Long postId, List<MultipartFile> files) {
        return postService.uploadImages(postId, files);
    }

    @Transactional
    public void updateHotScore(CheerPost post) {
        postService.updateHotScore(post);
    }

    public void updateHotScoreForSync(CheerPost post) {
        postService.updateHotScoreForSync(post);
    }

    public List<PostImageDto> getPostImages(Long postId) {
        UserEntity me = current.getOrNull();
        CheerPost post = postService.findPostById(postId);
        Long viewerId = me != null ? me.getId() : null;

        publicVisibilityVerifier.validate(post.getAuthor(), viewerId, "게시글");

        return postService.getPostImages(postId);
    }

    // --- Helpers ---

    private PostDetailRes reconstructPostDetailRes(CheerPost post, UserEntity me) {
        boolean liked = me != null && interactionService.isPostLikedByUser(post.getId(), me.getId());
        boolean isBookmarked = me != null && interactionService.isPostBookmarkedByUser(post.getId(), me.getId());
        boolean isOwner = me != null && permissionValidator.isOwnerOrAdmin(me, post.getAuthor());
        boolean repostedByMe = me != null && interactionService.isPostRepostedByUser(post.getId(), me.getId());
        int bookmarkCount = interactionService.getBookmarkCount(post.getId());
        Map<Long, LinkedContentRes> linkedContentByPostId = resolveLinkedContent(post);

        return linkedContentByPostId.isEmpty()
                ? postDtoMapper.toPostDetailRes(
                        post, liked, isBookmarked, isOwner, repostedByMe, bookmarkCount)
                : postDtoMapper.toPostDetailRes(
                        post, liked, isBookmarked, isOwner, repostedByMe, bookmarkCount, linkedContentByPostId);
    }

    private CheerPostCreationResult toCreationResult(CheerPost post, UserEntity actor, boolean created) {
        if (!created) {
            return new CheerPostCreationResult(
                    Objects.requireNonNull(reconstructPostDetailRes(post, actor)),
                    false);
        }

        Map<Long, LinkedContentRes> linkedContentByPostId = resolveLinkedContent(post);
        PostDetailRes detail = Objects.requireNonNull(linkedContentByPostId.isEmpty()
                ? postDtoMapper.toNewPostDetailRes(post, actor)
                : postDtoMapper.toNewPostDetailRes(post, actor, linkedContentByPostId));
        return new CheerPostCreationResult(detail, created);
    }

    private Map<Long, LinkedContentRes> resolveLinkedContent(CheerPost post) {
        List<CheerPost> linkedCandidates = post.getRepostOf() == null
                ? List.of(post)
                : List.of(post, post.getRepostOf());
        boolean hasLinkedCandidate = linkedCandidates.stream()
                .anyMatch(candidate -> candidate.getPostType() == com.example.cheerboard.domain.PostType.CHECKIN
                        || candidate.getPostType() == com.example.cheerboard.domain.PostType.RECRUITMENT);
        return hasLinkedCandidate
                ? linkedPostService.resolveForPosts(linkedCandidates)
                : Collections.emptyMap();
    }

    private CheerPost reloadActiveLinkedPost(
            CreatePostReq req,
            DataIntegrityViolationException exception) {
        if ("CHECKIN".equals(req.postType())
                && req.diaryId() != null
                && req.partyId() == null
                && CheerLinkedPostConstraintDetector.isActiveDiaryConflict(exception)) {
            return postRepo.findFirstByDiaryIdAndDeletedFalse(req.diaryId()).orElse(null);
        }
        if ("RECRUITMENT".equals(req.postType())
                && req.partyId() != null
                && req.diaryId() == null
                && CheerLinkedPostConstraintDetector.isActivePartyConflict(exception)) {
            return postRepo.findFirstByPartyIdAndDeletedFalse(req.partyId()).orElse(null);
        }
        return null;
    }

    private <T> T inTransaction(Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        return new TransactionTemplate(transactionManager).execute(status -> action.get());
    }
}
