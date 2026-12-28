package com.example.cheerboard.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.repo.CheerPostRepostRepo;
import com.example.cheerboard.storage.entity.PostImage;
import com.example.cheerboard.storage.repository.PostImageRepository;
import com.example.cheerboard.storage.service.ImageService;
import com.example.media.entity.MediaDomain;
import com.example.media.service.CheerMediaPurgeReservation;
import com.example.media.service.MediaLinkService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.function.Consumer;

@Slf4j
@Service
@RequiredArgsConstructor
public class CheerPostDeletionService {

    private final CheerPostRepo postRepo;
    private final CheerPostRepostRepo repostRepo;
    private final UserRepository userRepo;
    private final ImageService imageService;
    private final PostImageRepository postImageRepository;
    private final PermissionValidator permissionValidator;
    private final RedisPostService redisPostService;
    private final MediaLinkService mediaLinkService;
    private final CheerPostTransactionBoundary transactionBoundary;
    private final CheerMediaPurgeReservation mediaPurgeReservation;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deletePost(Long id, UserEntity me, Consumer<CheerPost> hotScoreUpdater) {
        Long postId = Objects.requireNonNull(id);
        transactionBoundary.inWriteTransaction(() -> {
            CheerPost post = findPostByIdForWrite(postId);
            permissionValidator.validateOwnerOrAdmin(me, post.getAuthor(), "게시글 삭제");
            markPostDeleted(post, hotScoreUpdater);
            return null;
        });
        invalidateDeletedPostCaches(postId);
        cleanupSoftDeletedPost(postId);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deletePostByAdmin(Long id, Consumer<CheerPost> auditAction, Consumer<CheerPost> hotScoreUpdater) {
        Long postId = Objects.requireNonNull(id);
        transactionBoundary.inWriteTransaction(() -> {
            CheerPost post = postRepo.findByIdForWrite(postId)
                    .orElseThrow(() -> new IllegalArgumentException("게시글을 찾을 수 없습니다."));
            markPostDeleted(post, hotScoreUpdater);
            if (auditAction != null) {
                auditAction.accept(post);
            }
            return null;
        });
        invalidateDeletedPostCaches(postId);
        cleanupSoftDeletedPost(postId);
    }

    void markPostDeleted(CheerPost post, Consumer<CheerPost> hotScoreUpdater) {
        Objects.requireNonNull(post.getId());
        post.setDeleted(true);
        postRepo.saveAndFlush(post);
        if (post.isRepost()) {
            releaseRepostCount(post, hotScoreUpdater);
        }
    }

    /**
     * A soft-deleted repost stops counting toward its original, so the count and the "reposted" tracking row
     * drop in the same transaction as the soft delete. The later purge then only removes the row.
     */
    private void releaseRepostCount(CheerPost repost, Consumer<CheerPost> hotScoreUpdater) {
        // Read the original's id from the row instead of through the lazy association: a soft-deleted original is
        // hidden by @SQLRestriction, and initializing the proxy would fail and roll back this delete.
        Long originalId = postRepo.findRepostOfIdById(repost.getId()).orElse(null);
        if (originalId == null) {
            return;
        }
        if (repost.isSimpleRepost()) {
            repostRepo.deleteByPostIdAndUserId(originalId, repost.getAuthor().getId());
        }
        postRepo.decrementRepostCount(originalId);
        postRepo.findById(originalId).ifPresent(original -> {
            original.setRepostCount(readRepostCount(originalId));
            hotScoreUpdater.accept(original);
        });
    }

    private void invalidateDeletedPostCaches(Long id) {
        try {
            redisPostService.cacheHotStatus(id, false);
            redisPostService.removeFromHotList(id);
        } catch (RuntimeException ex) {
            log.warn("게시글 삭제 후 hot cache 무효화 실패. 스토리지 정리는 계속 진행합니다: postId={}", id, ex);
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean cleanupSoftDeletedPost(Long postId) {
        Long id = Objects.requireNonNull(postId);
        String token = java.util.UUID.randomUUID().toString();
        Integer claimed;
        try {
            claimed = transactionBoundary.inWriteTransaction(() -> {
                Long authorId = postRepo.findPurgeAuthorId(id).orElse(null);
                if (authorId == null) return 0;
                java.util.Set<Long> ownerIds = new java.util.TreeSet<>(mediaPurgeReservation.ownerIds(id));
                ownerIds.add(authorId);
                for (Long ownerId : ownerIds) {
                    if (userRepo.findByIdForWrite(ownerId).isEmpty()) {
                        throw new IllegalStateException("Post media owner no longer exists");
                    }
                }
                java.time.LocalDateTime now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
                int acquired = postRepo.claimPurge(id, token, now, now.plusMinutes(15));
                if (acquired != 1) return 0;
                if (!ownerIds.containsAll(mediaPurgeReservation.ownerIds(id))) {
                    throw new IllegalStateException("Post media ownership changed during purge claim");
                }
                mediaPurgeReservation.reserve(id, postImageRepository.findByPostIdOrderByCreatedAtAsc(id).stream()
                        .map(PostImage::getStoragePath).toList());
                return 1;
            });
        } catch (RuntimeException ex) {
            log.warn("게시글 정리 claim 실패. Soft Delete 상태를 유지하고 재시도합니다: postId={}", id, ex);
            deferUnclaimedPurge(id);
            return false;
        }
        if (claimed == null || claimed != 1) return false;
        // Re-check report history before the irreversible storage delete. A report filed after the claim must keep
        // its evidence media, so the storage objects are left alone.
        Boolean evidenceIntact = transactionBoundary.inWriteTransaction(() ->
                postRepo.lockClaimedPurge(id, token).isPresent() && !postRepo.existsReportByPostId(id));
        if (!Boolean.TRUE.equals(evidenceIntact)) {
            log.error("게시글 삭제 전 신고 이력 재확인 실패. 이미지 저장소를 건드리지 않습니다: postId={}", id);
            releasePurgeForRetry(id, token);
            return false;
        }
        boolean storageClean;
        try {
            storageClean = imageService.deleteImagesByPostId(id);
        } catch (RuntimeException ex) {
            log.error("게시글 이미지 정리 조회/삭제 실패. Soft Delete 및 이미지 경로를 보존하고 재시도합니다: postId={}", id, ex);
            releasePurgeForRetry(id, token);
            return false;
        }
        if (!storageClean) {
            log.warn("게시글 삭제 중 일부 이미지 삭제 실패. Soft Delete 상태 유지 및 스케줄러 위임: postId={}", id);
            releasePurgeForRetry(id, token);
            return false;
        }

        try {
            Boolean completed = transactionBoundary.inWriteTransaction(() -> {
                if (postRepo.lockClaimedPurge(id, token).isEmpty()) return false;
                mediaPurgeReservation.finish(id, postImageRepository.findByPostIdOrderByCreatedAtAsc(id).stream()
                        .map(PostImage::getStoragePath).toList());
                mediaLinkService.unlinkEntity(MediaDomain.CHEER, id);
                postImageRepository.deleteByPostId(id);
                // 0 rows: a report was filed after the claim, so the post must stay. Throwing rolls this transaction back.
                if (postRepo.hardDeleteById(id) != 1) {
                    throw new IllegalStateException("Post with report history cannot be hard deleted: postId=" + id);
                }
                return true;
            });
            return Boolean.TRUE.equals(completed);
        } catch (RuntimeException ex) {
            log.error("스토리지 정리 후 DB 삭제 트랜잭션 실패. 경로를 보존하고 스케줄러 재시도에 위임합니다: postId={}", id, ex);
            releasePurgeForRetry(id, token);
            return false;
        }
    }

    private void deferUnclaimedPurge(Long id) {
        try {
            transactionBoundary.inWriteTransaction(() -> {
                java.time.LocalDateTime now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
                return postRepo.deferUnclaimedPurge(id, now, now.plusMinutes(10));
            });
        } catch (RuntimeException ex) {
            log.warn("게시글 정리 실패 지연 예약에 실패했습니다: postId={}", id, ex);
        }
    }

    private void releasePurgeForRetry(Long id, String token) {
        try {
            transactionBoundary.inWriteTransaction(() -> postRepo.releasePurgeForRetry(
                    id, token, java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(10)));
        } catch (RuntimeException ex) {
            log.warn("게시글 정리 재시도 예약 실패; 임대 만료 후 다시 시도합니다: postId={}", id, ex);
        }
    }

    private CheerPost findPostByIdForWrite(Long postId) {
        return postRepo.findByIdForWrite(Objects.requireNonNull(postId))
                .orElseThrow(() -> new java.util.NoSuchElementException("게시글을 찾을 수 없습니다: " + postId));
    }

    private int readRepostCount(Long postId) {
        Integer count = postRepo.findRepostCountById(postId);
        return count == null ? 0 : count;
    }
}
