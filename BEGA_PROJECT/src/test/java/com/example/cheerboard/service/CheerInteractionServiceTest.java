package com.example.cheerboard.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.BlockService;
import com.example.auth.service.PublicVisibilityVerifier;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.CheerPostLike;
import com.example.cheerboard.domain.ReportReason;
import com.example.cheerboard.dto.LikeToggleResponse;
import com.example.cheerboard.dto.ReportRequest;
import com.example.cheerboard.repo.CheerBookmarkRepo;
import com.example.cheerboard.repo.CheerCommentLikeRepo;
import com.example.cheerboard.repo.CheerCommentRepo;
import com.example.cheerboard.repo.CheerPostLikeRepo;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.repo.CheerPostRepostRepo;
import com.example.cheerboard.repo.CheerReportRepo;
import com.example.notification.service.NotificationService;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.entity.MediaAssetStatus;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CheerInteractionServiceTest {

    @InjectMocks
    private CheerInteractionService interactionService;

    @Mock
    private CheerPostLikeRepo likeRepo;
    @Mock
    private CheerBookmarkRepo bookmarkRepo;
    @Mock
    private CheerCommentLikeRepo commentLikeRepo;
    @Mock
    private CheerReportRepo reportRepo;
    @Mock
    private CheerPostRepo postRepo;
    @Mock
    private CheerCommentRepo commentRepo;
    @Mock
    private CheerPostRepostRepo repostRepo;
    @Mock
    private UserRepository userRepo;
    @Mock
    private MediaAssetRepository mediaAssetRepository;
    @Mock
    private com.example.cheerboard.retention.ReportEvidenceMediaRetentionRepository evidenceRetentionRepository;
    @Mock
    private NotificationService notificationService;
    @Mock
    private BlockService blockService;
    @Mock
    private PublicVisibilityVerifier publicVisibilityVerifier;
    @Mock
    private PermissionValidator permissionValidator;
    @Mock
    private EntityManager entityManager;
    @Mock
    private CheerPostService postService;

    @Test
    @DisplayName("Toggle Like Success")
    void toggleLike_success() {
        // Given
        Long postId = 1L;
        Long userId = 100L;
        UserEntity me = UserEntity.builder().id(userId).name("Me").build();
        UserEntity author = UserEntity.builder().id(200L).name("Author").build();
        CheerPost post = CheerPost.builder().id(postId).author(author).likeCount(0).build();

        mockWriteEnabledAuthor(me);
        when(postRepo.findByIdForWrite(postId)).thenReturn(Optional.of(post));
        doNothing().when(publicVisibilityVerifier).validate(author, userId, "게시글");
        when(blockService.hasBidirectionalBlock(userId, author.getId())).thenReturn(false);
        lenient().when(userRepo.findById(anyLong())).thenReturn(Optional.of(author));

        // Case: Not liked yet -> Like
        when(likeRepo.existsById(any(CheerPostLike.Id.class))).thenReturn(false);
        when(likeRepo.countByPostId(postId)).thenReturn(1L);

        // When
        LikeToggleResponse res = interactionService.toggleLike(postId, me);

        // Then
        assertThat(res.liked()).isTrue();
        assertThat(res.likes()).isEqualTo(1);
        verify(likeRepo).save(any(CheerPostLike.class));
        verify(postService).updateHotScore(post);
        InOrder likeFlow = inOrder(likeRepo, postRepo, entityManager);
        likeFlow.verify(likeRepo).save(any(CheerPostLike.class));
        likeFlow.verify(entityManager).flush();
        likeFlow.verify(likeRepo).countByPostId(postId);
        likeFlow.verify(postRepo).setExactLikeCount(postId, 1);

        // Case: Liked -> Unlike
        // Reset mocks roughly or just verified flow 1.
        // For strictness, let's create a separate test or reset content.
        // Re-mock for unlike scenario
        post.setLikeCount(1);
        when(likeRepo.existsById(any(CheerPostLike.Id.class))).thenReturn(true);
        when(likeRepo.countByPostId(postId)).thenReturn(0L);

        // When
        res = interactionService.toggleLike(postId, me);

        // Then
        assertThat(res.liked()).isFalse();
        assertThat(res.likes()).isEqualTo(0);
        verify(likeRepo).deleteById(any(CheerPostLike.Id.class));
        InOrder unlikeFlow = inOrder(likeRepo, postRepo, entityManager);
        unlikeFlow.verify(likeRepo).save(any(CheerPostLike.class));
        unlikeFlow.verify(entityManager).flush();
        unlikeFlow.verify(likeRepo).countByPostId(postId);
        unlikeFlow.verify(postRepo).setExactLikeCount(postId, 1);
        unlikeFlow.verify(likeRepo).deleteById(any(CheerPostLike.Id.class));
        unlikeFlow.verify(entityManager).flush();
        unlikeFlow.verify(likeRepo).countByPostId(postId);
        unlikeFlow.verify(postRepo).setExactLikeCount(postId, 0);
    }

    @Test
    @DisplayName("Toggle Like rejects inaccessible private posts")
    void toggleLike_rejectsInaccessiblePrivatePost() {
        Long postId = 1L;
        Long userId = 100L;
        UserEntity me = UserEntity.builder().id(userId).name("Me").build();
        UserEntity author = UserEntity.builder().id(200L).name("Author").privateAccount(true).build();
        CheerPost post = CheerPost.builder().id(postId).author(author).build();

        mockWriteEnabledAuthor(me);
        when(postRepo.findByIdForWrite(postId)).thenReturn(Optional.of(post));
        doThrow(new org.springframework.security.access.AccessDeniedException("비공개 계정"))
                .when(publicVisibilityVerifier).validate(author, userId, "게시글");

        org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.security.access.AccessDeniedException.class,
                () -> interactionService.toggleLike(postId, me));

        verify(likeRepo, never()).save(any());
    }

    @Test
    @DisplayName("Rejects a new report after the author's account has been finalized")
    void reportPost_rejectsFinalizedTombstoneAfterLockingPost() {
        Long postId = 5L;
        UserEntity reporter = UserEntity.builder().id(100L).name("Reporter").build();
        UserEntity deletedAuthor = UserEntity.builder().id(200L).name("탈퇴한 사용자").build();
        CheerPost post = CheerPost.builder().id(postId).author(deletedAuthor).content("redacted").build();
        mockWriteEnabledAuthor(reporter);
        when(postRepo.findPurgeAuthorId(postId)).thenReturn(Optional.of(200L));
        when(userRepo.findByIdForWrite(200L)).thenReturn(Optional.of(deletedAuthor));
        when(postRepo.findByIdForWrite(postId)).thenReturn(Optional.of(post));
        when(userRepo.existsFinalizedTombstoneById(200L)).thenReturn(true);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> interactionService.reportPost(
                postId, new ReportRequest(ReportReason.OTHER, "synthetic reason"), reporter))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("탈퇴 처리된 게시글은 신고할 수 없습니다.");

        InOrder reportOrder = inOrder(postRepo, userRepo, reportRepo);
        reportOrder.verify(postRepo).findByIdForWrite(postId);
        reportOrder.verify(userRepo).existsFinalizedTombstoneById(200L);
        verify(reportRepo, never()).save(any());
    }

    @Test
    void reportPostRejectsStartedPurgeAndLocksUsersInIdOrder() {
        UserEntity reporter = UserEntity.builder().id(200L).name("Reporter").build();
        UserEntity author = UserEntity.builder().id(100L).name("Author").build();
        CheerPost post = CheerPost.builder().id(5L).author(author).build();
        mockWriteEnabledAuthor(reporter);
        when(userRepo.findByIdForWrite(100L)).thenReturn(Optional.of(author));
        when(postRepo.findPurgeAuthorId(5L)).thenReturn(Optional.of(100L));
        when(postRepo.findByIdForWrite(5L)).thenReturn(Optional.of(post));
        when(postRepo.findStartedPurgeIdsByAuthor(eq(100L), any(), any())).thenReturn(java.util.List.of(6L));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> interactionService.reportPost(
                5L, new ReportRequest(ReportReason.OTHER, "synthetic"), reporter))
                .isInstanceOf(com.example.common.exception.ConflictBusinessException.class);
        InOrder order = inOrder(userRepo);
        order.verify(userRepo).findByIdForWrite(100L);
        order.verify(userRepo, times(3)).findByIdForWrite(200L);
        verify(reportRepo, never()).save(any());
    }

    @Test
    void reportPostRejectsEvidenceDeletionAlreadyStartedForAuthor() {
        UserEntity reporter = UserEntity.builder().id(200L).name("Reporter").build();
        UserEntity author = UserEntity.builder().id(100L).name("Author").build();
        CheerPost post = CheerPost.builder().id(5L).author(author).build();
        mockWriteEnabledAuthor(reporter);
        when(userRepo.findByIdForWrite(100L)).thenReturn(Optional.of(author));
        when(postRepo.findPurgeAuthorId(5L)).thenReturn(Optional.of(100L));
        when(postRepo.findByIdForWrite(5L)).thenReturn(Optional.of(post));
        when(evidenceRetentionRepository.existsUnresolvedDeletionStartedByOwner(100L)).thenReturn(true);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> interactionService.reportPost(
                5L, new ReportRequest(ReportReason.OTHER, "synthetic"), reporter))
                .isInstanceOf(com.example.common.exception.ConflictBusinessException.class);
        verify(reportRepo, never()).save(any());
        InOrder order = inOrder(userRepo, evidenceRetentionRepository);
        order.verify(userRepo).findByIdForWrite(100L);
        order.verify(evidenceRetentionRepository).existsUnresolvedDeletionStartedByOwner(100L);
    }

    @Test
    void reportPostRejectsReservedAssetOwnedByAuthor() {
        UserEntity reporter = UserEntity.builder().id(200L).name("Reporter").build();
        UserEntity author = UserEntity.builder().id(100L).name("Author").build();
        CheerPost post = CheerPost.builder().id(5L).author(author).build();
        mockWriteEnabledAuthor(reporter);
        when(userRepo.findByIdForWrite(100L)).thenReturn(Optional.of(author));
        when(postRepo.findPurgeAuthorId(5L)).thenReturn(Optional.of(100L));
        when(postRepo.findByIdForWrite(5L)).thenReturn(Optional.of(post));
        when(mediaAssetRepository.existsOwnerPurgePendingNotStale(eq(100L), any())).thenReturn(true);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> interactionService.reportPost(
                5L, new ReportRequest(ReportReason.OTHER, "synthetic"), reporter))
                .isInstanceOf(com.example.common.exception.ConflictBusinessException.class);
        verify(reportRepo, never()).save(any());
    }

    @Test
    void inaccessiblePostDoesNotExposeOwnerPurgeState() {
        UserEntity reporter = UserEntity.builder().id(100L).name("Reporter").build();
        UserEntity author = UserEntity.builder().id(200L).name("Author").privateAccount(true).build();
        CheerPost post = CheerPost.builder().id(5L).author(author).build();
        mockWriteEnabledAuthor(reporter);
        when(userRepo.findByIdForWrite(200L)).thenReturn(Optional.of(author));
        when(postRepo.findPurgeAuthorId(5L)).thenReturn(Optional.of(200L));
        when(postRepo.findByIdForWrite(5L)).thenReturn(Optional.of(post));
        doThrow(new org.springframework.security.access.AccessDeniedException("비공개 계정"))
                .when(publicVisibilityVerifier).validate(author, 100L, "게시글");

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> interactionService.reportPost(
                5L, new ReportRequest(ReportReason.OTHER, "synthetic"), reporter))
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        verify(postRepo, never()).findStartedPurgeIdsByAuthor(anyLong(), any(), any());
        verify(evidenceRetentionRepository, never()).existsUnresolvedDeletionStartedByOwner(anyLong());
    }

    private void mockWriteEnabledAuthor(UserEntity me) {
        when(userRepo.findByIdForWrite(me.getId())).thenReturn(Optional.of(me));
        when(userRepo.lockUsableAuthorForWrite(me.getId())).thenReturn(Optional.of(me.getId()));
        lenient().when(userRepo.lockUsableAuthorForWriteWithTokenVersion(eq(me.getId()), anyInt()))
                .thenReturn(Optional.of(me.getId()));
        doNothing().when(entityManager).refresh(me);
    }
}
