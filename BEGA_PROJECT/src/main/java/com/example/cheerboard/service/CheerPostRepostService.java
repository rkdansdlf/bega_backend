package com.example.cheerboard.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.BlockService;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.CheerPostRepost;
import com.example.cheerboard.domain.PostType;
import com.example.cheerboard.dto.QuoteRepostReq;
import com.example.cheerboard.dto.RepostToggleResponse;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.repo.CheerPostRepostRepo;
import com.example.common.exception.RepostNotAllowedException;
import com.example.common.exception.RepostSelfNotAllowedException;
import com.example.common.exception.RepostTargetNotFoundException;
import com.example.common.service.AIModerationService;
import com.example.notification.service.NotificationService;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.Hibernate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.example.cheerboard.service.CheerServiceConstants.REPOST_CANCEL_NOT_ALLOWED_CODE;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_CANCEL_NOT_ALLOWED_ERROR;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_CYCLE_DETECTED_CODE;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_CYCLE_DETECTED_ERROR;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_NOT_A_REPOST_CODE;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_NOT_A_REPOST_ERROR;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_NOT_ALLOWED_BLOCKED_CODE;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_NOT_ALLOWED_BLOCKED_ERROR;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_NOT_ALLOWED_PRIVATE_CODE;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_NOT_ALLOWED_PRIVATE_ERROR;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_NOT_ALLOWED_SELF_ERROR;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_QUOTE_NOT_ALLOWED_CODE;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_QUOTE_NOT_ALLOWED_ERROR;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_SELF_NOT_ALLOWED_CODE;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_TARGET_NOT_FOUND_CODE;
import static com.example.cheerboard.service.CheerServiceConstants.REPOST_TARGET_NOT_FOUND_ERROR;

@Slf4j
@Service
@RequiredArgsConstructor
public class CheerPostRepostService {

    private final CheerPostRepo postRepo;
    private final CheerPostRepostRepo repostRepo;
    private final UserRepository userRepo;
    private final NotificationService notificationService;
    private final BlockService blockService;
    private final AIModerationService moderationService;
    private final EntityManager entityManager;
    private final CheerPostTransactionBoundary transactionBoundary;
    private final CheerPostDeletionService deletionService;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public RepostToggleResponse toggleRepost(Long postId, UserEntity me, Consumer<CheerPost> hotScoreUpdater) {
        try {
            return transactionBoundary.inWriteTransaction(() -> toggleRepostInTransaction(postId, me, hotScoreUpdater));
        } catch (DataIntegrityViolationException ex) {
            if (CheerRepostConstraintDetector.isDuplicateViolation(ex)) {
                return transactionBoundary.inReadOnlyTransaction(() -> {
                    UserEntity author = CheerAuthorWriteGuard.resolveWriteAuthor(me, userRepo, entityManager);
                    CheerPost original = resolveRepostActionTarget(author, postId, false);
                    return getSimpleRepostState(author, original);
                });
            }
            if (isDeletedAuthorReference(ex)) {
                transactionBoundary.inReadOnlyTransaction(() -> {
                    UserEntity author = CheerAuthorWriteGuard.resolveWriteAuthor(me, userRepo, entityManager);
                    CheerAuthorWriteGuard.ensureAuthorRecordStillExists(author, userRepo);
                    return null;
                });
            }
            throw ex;
        }
    }

    private RepostToggleResponse toggleRepostInTransaction(Long postId, UserEntity me, Consumer<CheerPost> hotScoreUpdater) {
        UserEntity author = CheerAuthorWriteGuard.resolveWriteAuthor(me, userRepo, entityManager);
        CheerPost original = resolveRepostActionTarget(author, postId, false);

        Optional<CheerPost> existing = postRepo.findByAuthorAndRepostOfAndRepostType(
                author, original, CheerPost.RepostType.SIMPLE);

        if (existing.isPresent()) {
            Optional<CheerPost> locked = postRepo.findByIdForWrite(existing.get().getId());
            if (locked.isEmpty()) {
                // Purged between the lookup and the lock: the repost is already gone, so report the unreposted state.
                return new RepostToggleResponse(false, readRepostCount(original.getId()));
            }
            if (postRepo.existsReportByPostId(locked.get().getId())) {
                deletionService.markPostDeleted(locked.get(), hotScoreUpdater);
                return new RepostToggleResponse(false, readRepostCount(original.getId()));
            }
            postRepo.delete(locked.get());
            repostRepo.deleteByPostIdAndUserId(original.getId(), author.getId());
            postRepo.decrementRepostCount(original.getId());
            hotScoreUpdater.accept(original);
            return new RepostToggleResponse(false, readRepostCount(original.getId()));
        }

        CheerPost repost = CheerPost.builder()
                .author(author)
                .team(original.getTeam())
                .repostOf(original)
                .repostType(CheerPost.RepostType.SIMPLE)
                .shareMode(CheerPost.ShareMode.INTERNAL_REPOST)
                .content("")
                .postType(PostType.NORMAL)
                .build();
        postRepo.save(Objects.requireNonNull(repost));
        createRepostTracking(original, author);
        postRepo.incrementRepostCount(original.getId());
        sendRepostNotification(author, original, "리포스트 알림");
        hotScoreUpdater.accept(original);
        return new RepostToggleResponse(true, readRepostCount(original.getId()));
    }

    @Transactional
    public CheerPost createQuoteRepost(Long originalPostId, QuoteRepostReq req, UserEntity me,
            Function<String, String> contentSanitizer, Consumer<CheerPost> hotScoreUpdater) {
        UserEntity author = CheerAuthorWriteGuard.resolveWriteAuthor(me, userRepo, entityManager);
        CheerPost original = resolveRepostActionTarget(author, originalPostId, true);

        AIModerationService.ModerationResult modResult = moderationService.checkContent(req.content());
        if (!modResult.isAllowed()) {
            log.warn("Post moderation blocked on quote repost. source={}, riskLevel={}, category={}, reason={}",
                    modResult.decisionSource(), modResult.riskLevel(), modResult.category(), modResult.reason());
            throw new IllegalArgumentException("부적절한 내용이 포함되어 리포스트를 작성할 수 없습니다.");
        }

        try {
            CheerPost quoteRepost = CheerPost.builder()
                    .author(author)
                    .team(original.getTeam())
                    .repostOf(original)
                    .repostType(CheerPost.RepostType.QUOTE)
                    .shareMode(CheerPost.ShareMode.INTERNAL_QUOTE)
                    .content(contentSanitizer.apply(req.content()))
                    .postType(PostType.NORMAL)
                    .build();
            postRepo.save(Objects.requireNonNull(quoteRepost));
            // incrementRepostCount clears the persistence context; the response still reads these.
            Hibernate.initialize(original.getAuthor());
            Hibernate.initialize(original.getTeam());
            postRepo.incrementRepostCount(original.getId());
            int updatedRepostCount = readRepostCount(original.getId());
            original.setRepostCount(updatedRepostCount);

            hotScoreUpdater.accept(original);
            sendRepostNotification(author, original, "인용 리포스트");

            return Objects.requireNonNull(quoteRepost);
        } catch (DataIntegrityViolationException ex) {
            if (isDeletedAuthorReference(ex)) {
                CheerAuthorWriteGuard.ensureAuthorRecordStillExists(author, userRepo);
            }
            throw ex;
        }
    }

    @Transactional
    public RepostToggleResponse cancelRepost(Long repostId, UserEntity me, Consumer<CheerPost> hotScoreUpdater) {
        UserEntity author = CheerAuthorWriteGuard.resolveWriteAuthor(me, userRepo, entityManager);

        try {
            CheerPost repost = findPostById(repostId);
            validateRepostCancelRequest(author, repost);
            findPostByIdForWrite(repost.getId());

            CheerPost original = requireRepostTarget(repost);
            if (postRepo.existsReportByPostId(repost.getId())) {
                deletionService.markPostDeleted(repost, hotScoreUpdater);
                return new RepostToggleResponse(false, original == null ? 0 : readRepostCount(original.getId()));
            }
            postRepo.delete(repost);

            if (original != null && original.getId() != null) {
                if (repost.isSimpleRepost()) {
                    repostRepo.deleteByPostIdAndUserId(original.getId(), author.getId());
                }
                postRepo.decrementRepostCount(original.getId());
                int updatedRepostCount = readRepostCount(original.getId());
                original.setRepostCount(updatedRepostCount);
                hotScoreUpdater.accept(original);
            }

            return new RepostToggleResponse(false, original == null ? 0 : readRepostCount(original.getId()));
        } catch (DataIntegrityViolationException ex) {
            if (isDeletedAuthorReference(ex)) {
                CheerAuthorWriteGuard.ensureAuthorRecordStillExists(author, userRepo);
            }
            throw ex;
        }
    }

    private CheerPost findPostById(Long postId) {
        return postRepo.findById(Objects.requireNonNull(postId))
                .orElseThrow(() -> new java.util.NoSuchElementException("게시글을 찾을 수 없습니다: " + postId));
    }

    private CheerPost findPostByIdForWrite(Long postId) {
        return postRepo.findByIdForWrite(Objects.requireNonNull(postId))
                .orElseThrow(() -> new java.util.NoSuchElementException("게시글을 찾을 수 없습니다: " + postId));
    }

    private CheerPost findPostForRepost(Long postId) {
        try {
            return findPostById(postId);
        } catch (java.util.NoSuchElementException ex) {
            throw new RepostTargetNotFoundException(REPOST_TARGET_NOT_FOUND_CODE, REPOST_TARGET_NOT_FOUND_ERROR);
        }
    }

    private CheerPost resolveRepostActionTarget(UserEntity actor, Long postId, boolean isQuote) {
        CheerPost target = findPostForRepost(postId);
        CheerPost resolvedTarget = isQuote ? target : resolveRepostRootPost(target);
        validateRepostPolicy(actor, target, resolvedTarget, isQuote);
        return resolvedTarget;
    }

    private void validateRepostPolicy(UserEntity actor, CheerPost originalTarget, CheerPost resolvedTarget,
            boolean isQuote) {
        if (actor.getId().equals(originalTarget.getAuthor().getId())) {
            throw new RepostSelfNotAllowedException(REPOST_SELF_NOT_ALLOWED_CODE, REPOST_NOT_ALLOWED_SELF_ERROR);
        }

        if (isQuote && originalTarget.isRepost()) {
            throw new RepostNotAllowedException(REPOST_QUOTE_NOT_ALLOWED_CODE, REPOST_QUOTE_NOT_ALLOWED_ERROR);
        }
        validateRepostTargetPolicy(actor, resolvedTarget);
    }

    private boolean isDeletedAuthorReference(DataIntegrityViolationException ex) {
        String message = ex.getMostSpecificCause() != null ? ex.getMostSpecificCause().getMessage() : ex.getMessage();
        if (message == null)
            return false;
        String lower = message.toLowerCase();
        if (!lower.contains("foreign key") || lower.contains("null value in column"))
            return false;
        boolean hasAuthorColumn = lower.contains("author_id") || lower.contains("user_id");
        return hasAuthorColumn && (lower.contains("users") || lower.contains("cheer_post"));
    }

    private RepostToggleResponse getSimpleRepostState(UserEntity author, CheerPost original) {
        boolean isCurrentlyReposted = repostRepo.existsByPostIdAndUserId(original.getId(), author.getId()) ||
                postRepo
                        .findByAuthorAndRepostOfAndRepostType(author, original, CheerPost.RepostType.SIMPLE)
                        .isPresent();
        return new RepostToggleResponse(isCurrentlyReposted, readRepostCount(original.getId()));
    }

    private CheerPost requireRepostTarget(CheerPost repost) {
        CheerPost target = repost.getRepostOf();
        return target;
    }

    private CheerPost resolveRepostRootPost(CheerPost post) {
        CheerPost current = post;
        int hops = 0;
        java.util.Set<Long> visited = new java.util.HashSet<>();

        while (current.isRepost()) {
            if (!visited.add(current.getId())) {
                throw new RepostNotAllowedException(REPOST_CYCLE_DETECTED_CODE, REPOST_CYCLE_DETECTED_ERROR);
            }

            CheerPost parent = current.getRepostOf();
            if (parent == null) {
                throw new RepostTargetNotFoundException(REPOST_TARGET_NOT_FOUND_CODE, REPOST_TARGET_NOT_FOUND_ERROR);
            }
            current = parent;
            if (++hops > 32) {
                throw new RepostNotAllowedException(REPOST_CYCLE_DETECTED_CODE, REPOST_CYCLE_DETECTED_ERROR);
            }
        }

        // Final check for the ultimate root
        if (!visited.add(current.getId()) && visited.size() > 1) {
            throw new RepostNotAllowedException(REPOST_CYCLE_DETECTED_CODE, REPOST_CYCLE_DETECTED_ERROR);
        }

        return current;
    }

    private void validateRepostTargetPolicy(UserEntity actor, CheerPost target) {
        if (actor.getId().equals(target.getAuthor().getId())) {
            throw new RepostSelfNotAllowedException(REPOST_SELF_NOT_ALLOWED_CODE, REPOST_NOT_ALLOWED_SELF_ERROR);
        }

        if (blockService.hasBidirectionalBlock(actor.getId(), target.getAuthor().getId())) {
            throw new RepostNotAllowedException(REPOST_NOT_ALLOWED_BLOCKED_CODE, REPOST_NOT_ALLOWED_BLOCKED_ERROR);
        }

        if (target.getAuthor().isPrivateAccount()) {
            throw new RepostNotAllowedException(REPOST_NOT_ALLOWED_PRIVATE_CODE, REPOST_NOT_ALLOWED_PRIVATE_ERROR);
        }
    }

    private void validateRepostCancelRequest(UserEntity actor, CheerPost repost) {
        if (!repost.isRepost()) {
            throw new RepostNotAllowedException(REPOST_NOT_A_REPOST_CODE, REPOST_NOT_A_REPOST_ERROR);
        }

        if (!repost.getAuthor().getId().equals(actor.getId())) {
            throw new RepostSelfNotAllowedException(REPOST_CANCEL_NOT_ALLOWED_CODE, REPOST_CANCEL_NOT_ALLOWED_ERROR);
        }
    }

    private void createRepostTracking(CheerPost originalPost, UserEntity author) {
        CheerPostRepost repostTracking = new CheerPostRepost();
        repostTracking.setId(new CheerPostRepost.Id(originalPost.getId(), author.getId()));
        repostTracking.setPost(originalPost);
        repostTracking.setUser(author);
        repostRepo.save(repostTracking);
    }

    private void sendRepostNotification(UserEntity actor, CheerPost originalPost, String notificationTitle) {
        if (actor.getId().equals(originalPost.getAuthor().getId())) {
            return;
        }

        try {
            String actorName = actor.getName() != null && !actor.getName().isBlank() ? actor.getName()
                    : actor.getEmail();
            notificationService.createNotification(
                    Objects.requireNonNull(originalPost.getAuthor().getId()),
                    com.example.notification.entity.Notification.NotificationType.POST_REPOST,
                    notificationTitle,
                    actorName + "님이 회원님의 게시글을 리포스트했습니다.",
                    originalPost.getId());
        } catch (Exception e) {
            log.warn("리포스트 알림 생성 실패: postId={}, error={}", originalPost.getId(), e.getMessage());
        }
    }

    private int readRepostCount(Long postId) {
        Integer count = postRepo.findRepostCountById(postId);
        return count == null ? 0 : count;
    }
}
