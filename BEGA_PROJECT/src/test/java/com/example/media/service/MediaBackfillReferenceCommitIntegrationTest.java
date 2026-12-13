package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.mate.adapter.ChatMediaMaintenanceAdapter;
import com.example.mate.entity.ChatMessage;
import com.example.mate.repository.ChatMessageRepository;
import com.example.mate.service.ChatImageService;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.entity.MediaAssetLink;
import com.example.media.entity.MediaLinkRole;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({MediaBackfillReferenceCommitService.class, MediaLinkService.class, ChatMediaMaintenanceAdapter.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MediaBackfillReferenceCommitIntegrationTest {
    @Autowired MediaBackfillReferenceCommitService commitService;
    @Autowired MediaLinkService links;
    @Autowired MediaAssetRepository assets;
    @Autowired MediaAssetLinkRepository assetLinks;
    @Autowired ChatMessageRepository messages;
    @Autowired com.example.media.service.port.ChatMediaReferenceMaintenance chatMaintenance;
    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean ChatMediaMaintenanceAdapter chatAdapter;
    @Autowired com.example.auth.repository.UserRepository users;
    @Autowired com.example.BegaDiary.Repository.BegaDiaryRepository diaries;
    @Autowired com.example.kbo.repository.GameRepository games;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @MockitoBean ChatImageService chatImageService;

    @Test
    void refreshRejectsStaleChatEntityAlreadyInPersistenceContext() {
        ChatMessage message = messages.saveAndFlush(ChatMessage.builder().partyId(1L).senderId(24L)
                .senderName("synthetic").message("test").imageUrl("old-image").build());
        try {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                assertThat(messages.findById(message.getId()).orElseThrow().getImageUrl()).isEqualTo("old-image");
                try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                    executor.submit(() -> jdbc.update("update chat_messages set image_url = ? where id = ?",
                            "new-user-image", message.getId())).get(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
                assertThatThrownBy(() -> commitService.commitChat(message.getId(), 24L, "old-image", null, false))
                        .isInstanceOf(IllegalStateException.class);
                status.setRollbackOnly();
            });
            assertThat(messages.findById(message.getId()).orElseThrow().getImageUrl()).isEqualTo("new-user-image");
        } finally {
            messages.deleteById(message.getId());
        }
    }

    @Test
    void chatPathWriteFailureRollsBackNewMediaLink() {
        ChatMessage message = messages.saveAndFlush(ChatMessage.builder().partyId(1L).senderId(24L)
                .senderName("synthetic").message("test").imageUrl("old-image").build());
        String key = "media/chat/24/write-failure.webp";
        MediaAsset asset = assets.saveAndFlush(MediaAsset.builder().ownerUserId(24L).domain(MediaDomain.CHAT)
                .status(MediaAssetStatus.READY).objectKey(key).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(1).declaredHeight(1)
                .uploadExpiresAt(LocalDateTime.now()).build());
        try {
            org.mockito.Mockito.doThrow(new IllegalStateException("synthetic path write failure"))
                    .when(chatAdapter).updateImageReference(message.getId(), key);
            assertThatThrownBy(() -> commitService.commitChat(message.getId(), 24L, "old-image", key, true))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(messages.findById(message.getId()).orElseThrow().getImageUrl()).isEqualTo("old-image");
            assertThat(assetLinks.findById(asset.getId())).isEmpty();
        } finally {
            assetLinks.deleteAll();
            assets.deleteById(asset.getId());
            messages.deleteById(message.getId());
        }
    }

    @Test
    void chatBackfillReportsLinkConflictWithoutCommittingNewPath() {
        ChatMessage message = messages.saveAndFlush(ChatMessage.builder().partyId(1L).senderId(24L)
                .senderName("synthetic").message("test").imageUrl("https://example.invalid/old").build());
        String key = "media/chat/24/backfill-conflict.webp";
        MediaAsset asset = assets.saveAndFlush(MediaAsset.builder().ownerUserId(24L).domain(MediaDomain.CHAT)
                .status(MediaAssetStatus.READY).objectKey(key).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(1).declaredHeight(1)
                .uploadExpiresAt(LocalDateTime.now()).build());
        var query = org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceQuery.class);
        org.mockito.Mockito.when(query.loadBatch(0, 100)).thenReturn(new com.example.media.service.port.ChatMediaReferenceBatch(
                java.util.List.of(new com.example.media.service.port.ChatMediaReference(message.getId(), 24L, message.getImageUrl())), false));
        org.mockito.Mockito.when(chatImageService.normalizeChatStoragePath(message.getImageUrl())).thenReturn(key);
        var service = new MediaMaintenanceService(assets, users, diaries, query,
                org.mockito.Mockito.mock(com.example.cheerboard.storage.strategy.StorageStrategy.class),
                org.mockito.Mockito.mock(com.example.cheerboard.storage.config.StorageConfig.class),
                org.mockito.Mockito.mock(com.example.profile.storage.service.ProfileImageService.class),
                org.mockito.Mockito.mock(com.example.cheerboard.storage.service.ImageService.class), chatMaintenance, links,
                org.mockito.Mockito.mock(MediaObjectKeyGuard.class), org.mockito.Mockito.mock(MediaUploadService.class),
                org.mockito.Mockito.mock(MediaFinalizeClaimService.class), org.mockito.Mockito.mock(MediaFinalizeAttemptCleanupService.class),
                commitService, org.mockito.Mockito.mock(com.example.common.image.ImageUtil.class));
        try {
            links.syncChatLink(message.getId() + 1000, 24L, key);
            var report = service.backfillExistingData(true, 100, java.util.List.of(MediaDomain.CHAT), false);
            assertThat(report.domains().getFirst().manualReviewCount()).isEqualTo(1);
            assertThat(report.domains().getFirst().normalizedCount()).isZero();
            assertThat(report.domains().getFirst().sampleNormalizedTargets()).isEmpty();
            assertThat(messages.findById(message.getId()).orElseThrow().getImageUrl()).isEqualTo("https://example.invalid/old");
            assertThat(assetLinks.findById(asset.getId()).orElseThrow().getEntityId()).isEqualTo(message.getId() + 1000);
        } finally {
            assetLinks.deleteAll();
            assets.deleteById(asset.getId());
            messages.deleteById(message.getId());
        }
    }

    @Test
    void concurrentChatEditWinsOverStaleBackfill() throws Exception {
        ChatMessage message = messages.saveAndFlush(ChatMessage.builder().partyId(1L).senderId(24L)
                .senderName("synthetic").message("test").imageUrl("old-image").build());
        var held = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var writer = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> {
                        var locked = messages.findByIdForUpdate(message.getId()).orElseThrow();
                        locked.setImageUrl("new-user-image");
                        held.countDown();
                        try {
                            if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(ex);
                        }
                    }));
            try {
                assertThat(held.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                var backfill = executor.submit(() -> commitService.commitChat(message.getId(), 24L, "old-image", null, false));
                assertThatThrownBy(() -> backfill.get(200, java.util.concurrent.TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                release.countDown();
                writer.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThatThrownBy(() -> backfill.get(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .hasCauseInstanceOf(IllegalStateException.class);
                assertThat(messages.findById(message.getId()).orElseThrow().getImageUrl()).isEqualTo("new-user-image");
            } finally {
                release.countDown();
            }
        } finally {
            messages.deleteById(message.getId());
        }
    }

    @Test
    void profileLinkConflictAndStaleSnapshotPreserveStoredPaths() {
        var user = users.saveAndFlush(com.example.auth.entity.UserEntity.builder().uniqueId(java.util.UUID.randomUUID())
                .handle("bf-profile").name("Synthetic").email("backfill-profile@example.invalid")
                .role("ROLE_USER").profileImageUrl("old-primary").profileFeedImageUrl("old-feed").build());
        String key = "media/profile/" + user.getId() + "/conflict.webp";
        var asset = assets.saveAndFlush(MediaAsset.builder().ownerUserId(user.getId()).domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY).objectKey(key).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(1).declaredHeight(1)
                .uploadExpiresAt(LocalDateTime.now()).build());
        try {
            assetLinks.saveAndFlush(MediaAssetLink.builder().assetId(asset.getId()).asset(asset).domain(MediaDomain.PROFILE)
                    .entityId(user.getId() + 1000).role(MediaLinkRole.PROFILE_PRIMARY).build());
            assertThatThrownBy(() -> commitService.commitProfile(user.getId(), "old-primary", "old-feed", key, null, true))
                    .isInstanceOf(RuntimeException.class);
            assertThat(users.findById(user.getId()).orElseThrow().getProfileImageUrl()).isEqualTo("old-primary");
            assertThatThrownBy(() -> commitService.commitProfile(user.getId(), "stale", "old-feed", null, null, false))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(users.findById(user.getId()).orElseThrow().getProfileFeedImageUrl()).isEqualTo("old-feed");
            assetLinks.deleteById(asset.getId());
            commitService.commitProfile(user.getId(), "old-primary", "old-feed", key, null, true);
            assertThat(users.findById(user.getId()).orElseThrow().getProfileImageUrl()).isEqualTo(key);
            assertThat(assetLinks.findById(asset.getId()).orElseThrow().getEntityId()).isEqualTo(user.getId());
        } finally {
            assetLinks.deleteAll();
            assets.deleteById(asset.getId());
            users.deleteById(user.getId());
        }
    }

    @Test
    void legacyProfileReplacementCommitsCleanupAssetsWithNewPointers() {
        var user = users.saveAndFlush(com.example.auth.entity.UserEntity.builder().uniqueId(java.util.UUID.randomUUID())
                .handle("legacyprof").name("Synthetic").email("legacy-profile-cleanup@example.invalid")
                .role("ROLE_USER").profileImageUrl("profiles/old-primary.webp")
                .profileFeedImageUrl("profiles/old-feed.webp").build());
        String oldPrimary = "profiles/" + user.getId() + "/old-primary.webp";
        String oldFeed = "profiles/" + user.getId() + "/feed/old-feed.webp";
        String newPrimary = "profiles/" + user.getId() + "/new-primary.webp";
        String newFeed = "profiles/" + user.getId() + "/feed-v3/new-feed.webp";
        user.setProfileImageUrl(oldPrimary);
        user.setProfileFeedImageUrl(oldFeed);
        users.saveAndFlush(user);
        try {
            commitService.commitProfile(
                    user.getId(), oldPrimary, oldFeed, newPrimary, newFeed, false,
                    List.of(oldPrimary, oldFeed, "profiles/999/foreign.webp", "https://social.example/avatar.webp"));

            var committedUser = users.findById(user.getId()).orElseThrow();
            assertThat(committedUser.getProfileImageUrl()).isEqualTo(newPrimary);
            assertThat(committedUser.getProfileFeedImageUrl()).isEqualTo(newFeed);
            var cleanupAssets = assets.findByObjectKeyIn(List.of(oldPrimary, oldFeed));
            assertThat(cleanupAssets).hasSize(2);
            assertThat(cleanupAssets).allSatisfy(asset -> {
                assertThat(asset.getOwnerUserId()).isEqualTo(user.getId());
                assertThat(asset.getDomain()).isEqualTo(MediaDomain.PROFILE);
                assertThat(asset.getStatus()).isEqualTo(MediaAssetStatus.READY);
                assertThat(asset.getStagingObjectKey()).isEqualTo(MediaAsset.CLEARED_STAGING_OBJECT_KEY);
                assertThat(asset.getStoredContentType()).isEqualTo(MediaAsset.LEGACY_PROFILE_CLEANUP_CONTENT_TYPE);
            });
            assertThat(assets.findByObjectKey("profiles/999/foreign.webp")).isEmpty();
            assertThat(assetLinks.findByDomainAndEntityId(MediaDomain.PROFILE, user.getId())).isEmpty();
        } finally {
            assets.deleteAll(assets.findByObjectKeyIn(List.of(oldPrimary, oldFeed)));
            assetLinks.deleteByDomainAndEntityId(MediaDomain.PROFILE, user.getId());
            users.deleteById(user.getId());
        }
    }

    @Test
    void unchangedManagedProfileIsLinkedBeforeOrphanCleanupCanSelectIt() {
        var user = users.saveAndFlush(com.example.auth.entity.UserEntity.builder().uniqueId(java.util.UUID.randomUUID())
                .handle("profilelink").name("Synthetic").email("profile-link@example.invalid")
                .role("ROLE_USER").profileImageUrl("https://synthetic.invalid/old").build());
        String key = "media/profile/" + user.getId() + "/current.webp";
        String feedKey = "media/profile-feed/" + user.getId() + "/current.webp";
        var primary = assets.saveAndFlush(MediaAsset.builder().ownerUserId(user.getId()).domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY).objectKey(key).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(1).declaredHeight(1)
                .uploadExpiresAt(LocalDateTime.now()).build());
        var feed = assets.saveAndFlush(MediaAsset.builder().ownerUserId(user.getId()).domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY).objectKey(feedKey).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(1).declaredHeight(1)
                .uploadExpiresAt(LocalDateTime.now()).derivedFrom(primary).build());
        var profiles = org.mockito.Mockito.mock(com.example.profile.storage.service.ProfileImageService.class);
        org.mockito.Mockito.when(profiles.normalizeProfileStoragePath("https://synthetic.invalid/old")).thenReturn(key);
        org.mockito.Mockito.when(profiles.normalizeProfileStoragePath(key)).thenReturn(key);
        var service = new com.example.auth.service.UserService(users,
                org.mockito.Mockito.mock(com.example.kbo.repository.TeamRepository.class),
                org.mockito.Mockito.mock(com.example.auth.repository.RefreshRepository.class),
                org.mockito.Mockito.mock(com.example.auth.repository.UserFollowRepository.class),
                org.mockito.Mockito.mock(com.example.auth.repository.UserBlockRepository.class),
                org.mockito.Mockito.mock(com.example.auth.repository.UserProviderRepository.class),
                org.mockito.Mockito.mock(org.springframework.security.crypto.password.PasswordEncoder.class),
                org.mockito.Mockito.mock(com.example.auth.util.JWTUtil.class), profiles, links,
                org.mockito.Mockito.mock(com.example.auth.service.AccountDeletionService.class),
                org.mockito.Mockito.mock(com.example.auth.service.AccountSecurityService.class),
                org.mockito.Mockito.mock(com.example.auth.service.AuthSessionService.class),
                org.mockito.Mockito.mock(com.example.auth.service.LoginAttemptService.class));
        try {
            var request = com.example.mypage.dto.UserProfileDto.builder().name("Synthetic").profileImageUrl(key).build();
            new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> service.updateProfile(user.getId(), request));
            assertThat(assetLinks.findById(primary.getId())).isPresent();
            assertThat(assetLinks.findById(feed.getId())).isPresent();
            assertThat(users.findById(user.getId()).orElseThrow().getProfileFeedImageUrl()).isEqualTo(feedKey);
            assertThat(assets.findUnlinkedAssetsOlderThan(MediaAssetStatus.READY, LocalDateTime.now().plusSeconds(1),
                    org.springframework.data.domain.PageRequest.of(0, 10))).isEmpty();
        } finally {
            assetLinks.deleteAll();
            assets.deleteById(feed.getId());
            assets.deleteById(primary.getId());
            users.deleteById(user.getId());
        }
    }

    @Test
    void diaryLinkConflictAndStaleSnapshotPreserveStoredPaths() {
        var user = users.saveAndFlush(com.example.auth.entity.UserEntity.builder().uniqueId(java.util.UUID.randomUUID())
                .handle("bf-diary").name("Synthetic").email("backfill-diary@example.invalid").role("ROLE_USER").build());
        var game = games.saveAndFlush(com.example.kbo.entity.GameEntity.builder().gameId("synthetic-backfill")
                .gameDate(java.time.LocalDate.of(2026, 1, 1)).build());
        var diary = diaries.saveAndFlush(com.example.BegaDiary.Entity.BegaDiary.builder().user(user).game(game)
                .diaryDate(java.time.LocalDate.of(2026, 1, 1)).team("synthetic").stadium("synthetic")
                .mood(com.example.BegaDiary.Entity.BegaDiary.DiaryEmoji.HAPPY)
                .type(com.example.BegaDiary.Entity.BegaDiary.DiaryType.ATTENDED)
                .photoUrls(new java.util.ArrayList<>(java.util.List.of("old-image"))).build());
        String key = "media/diary/" + user.getId() + "/conflict.webp";
        var asset = assets.saveAndFlush(MediaAsset.builder().ownerUserId(user.getId()).domain(MediaDomain.DIARY)
                .status(MediaAssetStatus.READY).objectKey(key).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(1).declaredHeight(1)
                .uploadExpiresAt(LocalDateTime.now()).build());
        try {
            var snapshots = commitService.loadDiarySnapshots(org.springframework.data.domain.PageRequest.of(0, 1));
            assertThat(snapshots.getContent()).singleElement().satisfies(snapshot -> {
                assertThat(snapshot.id()).isEqualTo(diary.getId());
                assertThat(snapshot.photoUrls()).containsExactly("old-image");
            });
            var locked = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var writer = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                        .executeWithoutResult(status -> {
                            var current = diaries.findOwnedByIdForUpdate(diary.getId(), user.getId()).orElseThrow();
                            current.getPhotoUrls().clear();
                            current.getPhotoUrls().add("user-image");
                            locked.countDown();
                            try {
                                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(ex);
                            }
                        }));
                assertThat(locked.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                var backfill = executor.submit(() -> commitService.commitDiary(diary.getId(), user.getId(),
                        java.util.List.of("old-image"), java.util.List.of(), false));
                try {
                    assertThatThrownBy(() -> backfill.get(150, java.util.concurrent.TimeUnit.MILLISECONDS))
                            .isInstanceOf(java.util.concurrent.TimeoutException.class);
                } finally {
                    release.countDown();
                }
                writer.get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertThatThrownBy(() -> backfill.get(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .hasCauseInstanceOf(IllegalStateException.class);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ex) {
                throw new IllegalStateException(ex);
            }
            assertThat(jdbc.queryForObject("select photo_urls from bega_diary_photo_urls where bega_diary_id = ?", String.class, diary.getId()))
                    .isEqualTo("user-image");
            jdbc.update("update bega_diary_photo_urls set photo_urls = ? where bega_diary_id = ?", "old-image", diary.getId());
            assetLinks.saveAndFlush(MediaAssetLink.builder().assetId(asset.getId()).asset(asset).domain(MediaDomain.DIARY)
                    .entityId(diary.getId() + 1000).role(MediaLinkRole.DIARY_PHOTO).build());
            assertThatThrownBy(() -> commitService.commitDiary(diary.getId(), user.getId(), java.util.List.of("old-image"),
                    java.util.List.of(key), true)).isInstanceOf(RuntimeException.class);
            assertThat(jdbc.queryForObject("select photo_urls from bega_diary_photo_urls where bega_diary_id = ?", String.class, diary.getId()))
                    .isEqualTo("old-image");
            assertThatThrownBy(() -> commitService.commitDiary(diary.getId(), user.getId(), java.util.List.of("stale"),
                    java.util.List.of(), false)).isInstanceOf(IllegalStateException.class);
            assetLinks.deleteById(asset.getId());
            commitService.commitDiary(diary.getId(), user.getId(), java.util.List.of("old-image"), java.util.List.of(key), true);
            assertThat(jdbc.queryForObject("select photo_urls from bega_diary_photo_urls where bega_diary_id = ?", String.class, diary.getId()))
                    .isEqualTo(key);
            assertThat(assetLinks.findById(asset.getId()).orElseThrow().getEntityId()).isEqualTo(diary.getId());
        } finally {
            assetLinks.deleteAll();
            assets.deleteById(asset.getId());
            diaries.deleteById(diary.getId());
            games.deleteById(game.getId());
            users.deleteById(user.getId());
        }
    }

    @Test
    void linkConflictRollsBackChatReferenceAndStaleSnapshotIsRejected() {
        ChatMessage message = messages.saveAndFlush(ChatMessage.builder().partyId(1L).senderId(24L)
                .senderName("synthetic").message("test").imageUrl("old-image").build());
        String key = "media/chat/24/committed.webp";
        MediaAsset asset = assets.saveAndFlush(MediaAsset.builder().ownerUserId(24L).domain(MediaDomain.CHAT)
                .status(MediaAssetStatus.READY).objectKey(key).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(1).declaredHeight(1)
                .uploadExpiresAt(LocalDateTime.now()).build());
        try {
            links.syncChatLink(message.getId() + 1000, 24L, key);
            assertThatThrownBy(() -> commitService.commitChat(message.getId(), 24L, "old-image", key, true))
                    .isInstanceOf(RuntimeException.class);
            assertThat(messages.findById(message.getId()).orElseThrow().getImageUrl()).isEqualTo("old-image");
            assertThat(assetLinks.findById(asset.getId()).orElseThrow().getEntityId()).isEqualTo(message.getId() + 1000);
            assertThatThrownBy(() -> commitService.commitChat(message.getId(), 24L, "stale-image", null, false))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> commitService.commitChat(message.getId(), null, "old-image", null, false))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(messages.findById(message.getId()).orElseThrow().getImageUrl()).isEqualTo("old-image");
            assetLinks.deleteById(asset.getId());
            commitService.commitChat(message.getId(), 24L, "old-image", key, true);
            assertThat(messages.findById(message.getId()).orElseThrow().getImageUrl()).isEqualTo(key);
            assertThat(assetLinks.findById(asset.getId()).orElseThrow().getEntityId()).isEqualTo(message.getId());
        } finally {
            assetLinks.deleteAll();
            assets.deleteById(asset.getId());
            messages.deleteById(message.getId());
        }
    }
}
