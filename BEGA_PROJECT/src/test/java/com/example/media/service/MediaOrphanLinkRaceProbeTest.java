package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.common.image.ImageOptimizationMetricsService;
import com.example.common.image.ImageUtil;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaAssetLink;
import com.example.media.entity.MediaDomain;
import com.example.media.entity.MediaLinkRole;
import com.example.media.service.port.ChatMediaReferenceMaintenance;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;

@DataJpaTest
@Import({MediaUploadService.class, MediaLinkService.class, MediaFinalizeClaimService.class,
        MediaCleanupReferenceGuard.class, MediaBackfillReferenceCommitService.class,
        MediaObjectKeyGuard.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MediaOrphanLinkRaceProbeTest {
    @Autowired MediaUploadService uploadService;
    @Autowired MediaLinkService linkService;
    @Autowired MediaFinalizeClaimService claimService;
    @Autowired MediaBackfillReferenceCommitService profileCommitService;
    @Autowired MediaObjectKeyGuard profileKeyGuard;
    @MockitoSpyBean MediaAssetRepository assets;
    @Autowired MediaAssetLinkRepository links;
    @Autowired com.example.auth.repository.UserRepository users;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean StorageStrategy storage;
    @MockitoBean StorageConfig config;
    @MockitoBean MediaFinalizeAttemptCleanupService attemptCleanupService;
    @MockitoBean MediaUploadValidationService validationService;
    @MockitoBean MediaQuotaService quotaService;
    @MockitoBean MediaRateLimitService rateLimitService;
    @MockitoBean ImageUtil imageUtil;
    @MockitoBean ImageOptimizationMetricsService metricsService;
    @MockitoBean ChatMediaReferenceMaintenance chatMediaReferenceMaintenance;

    @BeforeEach
    void clearSyntheticAssets() {
        links.deleteAll();
        jdbc.update("UPDATE media_assets SET derived_from_asset_id = NULL WHERE derived_from_asset_id IS NOT NULL");
        assets.deleteAll();
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(config.getCheerBucket()).thenReturn("synthetic-chat");
        when(config.getProfileBucket()).thenReturn("synthetic-profile");
    }

    @Test
    void linkingAfterOrphanSelectionMustNotDeleteLinkedObject() throws Exception {
        var tx = new TransactionTemplate(transactionManager);
        Long id = tx.execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(7L).domain(MediaDomain.SEAT_VIEW).status(MediaAssetStatus.READY)
                .objectKey("media/seat-view/7/probe.webp").stagingObjectKey("staging/probe")
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
        var selected = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            Object result = assets.findUnlinkedAssetsOlderThan(invocation.getArgument(0), invocation.getArgument(1));
            selected.countDown();
            if (!resume.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("probe timed out");
            return result;
        }).when(assets).findUnlinkedAssetsOlderThan(any(), any(), any(Pageable.class));
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.empty());
        var executor = Executors.newSingleThreadExecutor();
        try {
            var cleanup = executor.submit(() -> uploadService.cleanupUnlinkedReadyAssets());
            if (!selected.await(30, TimeUnit.SECONDS)) {
                cleanup.get(1, TimeUnit.SECONDS);
                throw new AssertionError("cleanup did not reach orphan selection");
            }
            linkService.linkSeatViewAsset(7L, "media/seat-view/7/probe.webp", 501L);
            resume.countDown();
            cleanup.get(30, TimeUnit.SECONDS);
            assertThat(links.existsByAssetId(id)).isTrue();
            assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteChecked(any(), any());
        } finally {
            resume.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void legacyProfileCleanupReservationRetriesTransientStorageFailure() {
        var user = users.saveAndFlush(com.example.auth.entity.UserEntity.builder()
                .uniqueId(java.util.UUID.randomUUID())
                .handle("legacyretry")
                .name("Synthetic")
                .email("legacy-profile-retry@example.invalid")
                .role("ROLE_USER")
                .profileImageUrl("profiles/old.webp")
                .build());
        String oldKey = "profiles/" + user.getId() + "/old.webp";
        String newKey = "profiles/" + user.getId() + "/new.webp";
        user.setProfileImageUrl(oldKey);
        users.saveAndFlush(user);
        try {
            profileCommitService.commitProfile(
                    user.getId(), oldKey, null, newKey, null, false, List.of(oldKey));
            MediaAsset cleanupAsset = assets.findByObjectKey(oldKey).orElseThrow();
            cleanupAsset.setCreatedAt(LocalDateTime.now().minusDays(2));
            assets.saveAndFlush(cleanupAsset);

            when(config.getMediaOrphanRetentionHours()).thenReturn(24);
            when(config.getMediaCleanupBatchSize()).thenReturn(100);
            when(config.getProfileBucket()).thenReturn("synthetic-profile");
            when(attemptCleanupService.cleanupForAsset(cleanupAsset.getId())).thenReturn(true);
            when(storage.deleteChecked("synthetic-profile", oldKey))
                    .thenReturn(Mono.error(new RuntimeException("synthetic transient failure")), Mono.empty());
            when(storage.exists("synthetic-profile", oldKey)).thenReturn(Mono.just(false));

            var firstAttempt = uploadService.cleanupUnlinkedReadyAssets();

            assertThat(firstAttempt.errorCount()).isEqualTo(1);
            MediaAsset tombstone = assets.findById(cleanupAsset.getId()).orElseThrow();
            assertThat(tombstone.getStatus()).isEqualTo(MediaAssetStatus.DELETED);
            assertThat(tombstone.getObjectKey()).isEqualTo(oldKey);
            assertThat(tombstone.getFinalizeCleanupVerifiedAt()).isNull();
            assertThat(users.findById(user.getId()).orElseThrow().getProfileImageUrl()).isEqualTo(newKey);

            tombstone.setFinalizeLeaseUntil(LocalDateTime.now().minusMinutes(1));
            assets.saveAndFlush(tombstone);
            uploadService.cleanupDeletedFinalizeTombstones();

            MediaAsset retried = assets.findById(cleanupAsset.getId()).orElseThrow();
            assertThat(retried.getFinalizeCleanupVerifiedAt()).isNotNull();
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.times(2))
                    .deleteChecked("synthetic-profile", oldKey);
        } finally {
            assets.findByObjectKey(oldKey).ifPresent(asset -> assets.deleteById(asset.getId()));
            users.deleteById(user.getId());
        }
    }

    @Test
    void profileReferenceCommittedBeforeCleanupClaimKeepsLegacyObject() throws Exception {
        var user = users.saveAndFlush(com.example.auth.entity.UserEntity.builder()
                .uniqueId(java.util.UUID.randomUUID())
                .handle("legacyref")
                .name("Synthetic")
                .email("legacy-profile-reference@example.invalid")
                .role("ROLE_USER")
                .profileImageUrl("profiles/current.webp")
                .build());
        String oldKey = "profiles/" + user.getId() + "/reserved.webp";
        Long assetId = assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(user.getId()).domain(MediaDomain.PROFILE).status(MediaAssetStatus.READY)
                .objectKey(oldKey).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("application/octet-stream").declaredBytes(0L).declaredWidth(0).declaredHeight(0)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId();
        CountDownLatch writerLocked = new CountDownLatch(1);
        CountDownLatch finishWriter = new CountDownLatch(1);
        AtomicLong writerSession = new AtomicLong();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var writer = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                var lockedUser = users.findByIdForWrite(user.getId()).orElseThrow();
                writerSession.set(jdbc.queryForObject("SELECT SESSION_ID()", Long.class));
                profileKeyGuard.requireProfileWriteKey(oldKey, user.getId());
                lockedUser.setProfileImageUrl(oldKey);
                users.saveAndFlush(lockedUser);
                writerLocked.countDown();
                try {
                    if (!finishWriter.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("writer timed out");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            }));
            try {
                assertThat(writerLocked.await(20, TimeUnit.SECONDS)).isTrue();
                var cleanup = executor.submit(() -> claimService.claimUnlinkedMediaForCleanup(
                        assetId, user.getId(), MediaDomain.PROFILE, LocalDateTime.now().minusDays(1)));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                boolean blocked = false;
                while (System.nanoTime() < deadline) {
                    Integer waiters = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = ?",
                            Integer.class, writerSession.get());
                    if (waiters != null && waiters > 0) {
                        blocked = true;
                        break;
                    }
                    Thread.sleep(10);
                }
                assertThat(blocked).isTrue();
                finishWriter.countDown();
                writer.get(20, TimeUnit.SECONDS);
                assertThat(cleanup.get(20, TimeUnit.SECONDS)).isEmpty();
            } finally {
                finishWriter.countDown();
            }
        } finally {
            users.deleteById(user.getId());
            assets.deleteById(assetId);
        }
        assertThat(users.findById(user.getId())).isEmpty();
    }

    @Test
    void legacyProfileKeyCannotBeReusedAfterCleanupClaim() {
        var user = users.saveAndFlush(com.example.auth.entity.UserEntity.builder()
                .uniqueId(java.util.UUID.randomUUID())
                .handle("legacygone")
                .name("Synthetic")
                .email("legacy-profile-cleaned@example.invalid")
                .role("ROLE_USER")
                .profileImageUrl("profiles/current.webp")
                .build());
        String oldKey = "profiles/" + user.getId() + "/claimed.webp";
        MediaAsset asset = assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(user.getId()).domain(MediaDomain.PROFILE).status(MediaAssetStatus.READY)
                .objectKey(oldKey).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("application/octet-stream").declaredBytes(0L).declaredWidth(0).declaredHeight(0)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build());
        try {
            assertThat(claimService.claimUnlinkedMediaForCleanup(
                    asset.getId(), user.getId(), MediaDomain.PROFILE, LocalDateTime.now().minusDays(1))).isPresent();

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> new TransactionTemplate(transactionManager).execute(status -> {
                var lockedUser = users.findByIdForWrite(user.getId()).orElseThrow();
                profileKeyGuard.requireProfileWriteKey(oldKey, user.getId());
                lockedUser.setProfileImageUrl(oldKey);
                users.saveAndFlush(lockedUser);
                return null;
            })).isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);

            assertThat(users.findById(user.getId()).orElseThrow().getProfileImageUrl())
                    .isEqualTo("profiles/current.webp");
        } finally {
            users.deleteById(user.getId());
            assets.deleteById(asset.getId());
        }
    }

    @Test
    void committedSeatViewOrphanClaimRejectsLinkBeforeStorageCompletes() throws Exception {
        String key = "media/seat-view/7/orphan-first.webp";
        Long id = new TransactionTemplate(transactionManager).execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(7L).domain(MediaDomain.SEAT_VIEW).status(MediaAssetStatus.READY)
                .objectKey(key).stagingObjectKey("staging/orphan-first")
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        CountDownLatch storageStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.fromRunnable(() -> {
            storageStarted.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("storage timeout");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }));
        when(storage.exists(any(), any())).thenReturn(Mono.just(false));
        when(attemptCleanupService.cleanupForAsset(id)).thenReturn(true);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cleanup = executor.submit(() -> uploadService.cleanupUnlinkedReadyAssets());
            try {
                assertThat(storageStarted.await(5, TimeUnit.SECONDS)).isTrue();
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> linkService.linkSeatViewAsset(7L, key, 502L))
                        .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
            } finally {
                release.countDown();
            }
            cleanup.get(10, TimeUnit.SECONDS);
        }
        assertThat(links.existsByAssetId(id)).isFalse();
        assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.DELETED);
    }

    @Test
    void diaryObjectStillReferencedBySeatViewIsNotAnOrphan() {
        String key = "media/diary/7/shared-seat-view.webp";
        Long id = new TransactionTemplate(transactionManager).execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(7L).domain(MediaDomain.DIARY).status(MediaAssetStatus.READY)
                .objectKey(key).stagingObjectKey("staging/shared-seat-view")
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
        jdbc.update("INSERT INTO seat_view_photo (user_id, storage_path, source_type, user_selected, reward_granted, createdat, updatedat) VALUES (?, ?, ?, ?, ?, ?, ?)",
                7L, "synthetic-bucket/" + key, "DIARY_UPLOAD", false, false, LocalDateTime.now(), LocalDateTime.now());
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> uploadService.deleteUpload(7L, id))
                    .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
            assertThat(claimService.claimUnlinkedMediaForCleanup(id, 7L, MediaDomain.DIARY, LocalDateTime.now().minusDays(1)))
                    .isEmpty();
            assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteChecked(any(), any());
        } finally {
            jdbc.update("DELETE FROM seat_view_photo WHERE storage_path = ?", "synthetic-bucket/" + key);
        }
        String url = "https://synthetic.invalid/synthetic-bucket/" + key + "?fake=1";
        jdbc.update("INSERT INTO seat_view_photo (user_id, storage_path, source_type, user_selected, reward_granted, createdat, updatedat) VALUES (?, ?, ?, ?, ?, ?, ?)",
                7L, url, "DIARY_UPLOAD", false, false, LocalDateTime.now(), LocalDateTime.now());
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> uploadService.deleteUpload(7L, id))
                    .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
            assertThat(claimService.claimUnlinkedMediaForCleanup(id, 7L, MediaDomain.DIARY, LocalDateTime.now().minusDays(1)))
                    .isEmpty();
        } finally {
            jdbc.update("DELETE FROM seat_view_photo WHERE storage_path = ?", url);
        }
        when(config.getDiaryBucket()).thenReturn("media");
        String shorterAlias = "\tdiary/7/shared-seat-view.webp\t";
        jdbc.update("INSERT INTO seat_view_photo (user_id, storage_path, source_type, user_selected, reward_granted, createdat, updatedat) VALUES (?, ?, ?, ?, ?, ?, ?)",
                7L, shorterAlias, "DIARY_UPLOAD", false, false, LocalDateTime.now(), LocalDateTime.now());
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> uploadService.deleteUpload(7L, id))
                    .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
            assertThat(claimService.claimUnlinkedMediaForCleanup(id, 7L, MediaDomain.DIARY, LocalDateTime.now().minusDays(1)))
                    .isEmpty();
        } finally {
            jdbc.update("DELETE FROM seat_view_photo WHERE storage_path = ?", shorterAlias);
        }
    }

    @Test
    void deletingDiaryLinkPreservesManagedObjectUsedByAnotherSeatViewEvenAfterRollback() {
        String key = "media/diary/7/shared-other-diary.webp";
        Long id = new TransactionTemplate(transactionManager).execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(7L).domain(MediaDomain.DIARY).status(MediaAssetStatus.READY)
                .objectKey(key).stagingObjectKey("staging/shared-other-diary")
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
        linkService.syncDiaryLinks(101L, 7L, java.util.List.of(key));
        jdbc.update("INSERT INTO seat_view_photo (user_id, storage_path, source_type, user_selected, reward_granted, createdat, updatedat) VALUES (?, ?, ?, ?, ?, ?, ?)",
                7L, key, "DIARY_UPLOAD", false, false, LocalDateTime.now(), LocalDateTime.now());
        var guard = org.mockito.Mockito.mock(MediaObjectKeyGuard.class);
        when(guard.canReadDiaryKey(key, 7L, 101L)).thenReturn(true);
        when(storage.delete("synthetic-bucket", key)).thenReturn(Mono.empty());
        var imageService = new com.example.cheerboard.storage.service.ImageService(
                org.mockito.Mockito.mock(com.example.cheerboard.storage.repository.PostImageRepository.class),
                org.mockito.Mockito.mock(com.example.cheerboard.repo.CheerPostRepo.class), storage,
                org.mockito.Mockito.mock(com.example.cheerboard.storage.validator.ImageValidator.class), config,
                org.mockito.Mockito.mock(com.example.cheerboard.config.CurrentUser.class),
                org.mockito.Mockito.mock(com.example.cheerboard.service.PermissionValidator.class),
                org.mockito.Mockito.mock(org.springframework.cache.CacheManager.class),
                org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class), imageUtil, metricsService,
                org.mockito.Mockito.mock(com.example.auth.service.PublicVisibilityVerifier.class), guard,
                org.mockito.Mockito.mock(CheerIndividualMediaDeletion.class), transactionManager,
                org.mockito.Mockito.mock(com.example.media.repository.MediaAssetRepository.class),
                org.mockito.Mockito.mock(com.example.media.repository.MediaAssetLinkRepository.class),
                org.mockito.Mockito.mock(com.example.cheerboard.storage.service.CheerPostPurgeReferenceGuard.class),
                org.mockito.Mockito.mock(DiaryDirectMediaUploadService.class));
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                imageService.deleteDiaryImages(java.util.List.of(key), 7L, 101L).block();
                linkService.unlinkEntity(MediaDomain.DIARY, 101L);
                status.setRollbackOnly();
            });
            assertThat(links.existsByAssetId(id)).isTrue();
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                imageService.deleteDiaryImages(java.util.List.of(key), 7L, 101L).block();
                linkService.unlinkEntity(MediaDomain.DIARY, 101L);
            });
            assertThat(links.existsByAssetId(id)).isFalse();
            assertThat(claimService.claimUnlinkedMediaForCleanup(id, 7L, MediaDomain.DIARY, LocalDateTime.now().minusDays(1)))
                    .isEmpty();
            assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).delete(any(), any());
        } finally {
            jdbc.update("DELETE FROM seat_view_photo WHERE storage_path = ?", key);
        }
    }

    @Test
    void seatViewCommitBeforeWaitingOrphanClaimKeepsTheDiaryObject() throws Exception {
        String key = "media/diary/7/seat-writer-first.webp";
        Long id = new TransactionTemplate(transactionManager).execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(7L).domain(MediaDomain.DIARY).status(MediaAssetStatus.READY)
                .objectKey(key).stagingObjectKey("staging/seat-writer-first")
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
        CountDownLatch writerLocked = new CountDownLatch(1);
        CountDownLatch finishWriter = new CountDownLatch(1);
        AtomicLong writerSession = new AtomicLong();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var writer = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                writerSession.set(jdbc.queryForObject("SELECT SESSION_ID()", Long.class));
                linkService.lockDiaryAssetsForSeatView(7L, java.util.List.of(key));
                jdbc.update("INSERT INTO seat_view_photo (user_id, storage_path, source_type, user_selected, reward_granted, createdat, updatedat) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        7L, key, "DIARY_UPLOAD", false, false, LocalDateTime.now(), LocalDateTime.now());
                writerLocked.countDown();
                try {
                    if (!finishWriter.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("claim did not block");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            }));
            try {
                assertThat(writerLocked.await(20, TimeUnit.SECONDS)).isTrue();
                var cleanup = executor.submit(() -> claimService.claimUnlinkedMediaForCleanup(
                        id, 7L, MediaDomain.DIARY, LocalDateTime.now().minusDays(1)));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                boolean blocked = false;
                while (System.nanoTime() < deadline) {
                    Integer waiters = jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID = ?", Integer.class, writerSession.get());
                    if (waiters != null && waiters > 0) { blocked = true; break; }
                    Thread.sleep(10);
                }
                assertThat(blocked).isTrue();
                finishWriter.countDown();
                writer.get(20, TimeUnit.SECONDS);
                assertThat(cleanup.get(20, TimeUnit.SECONDS)).isEmpty();
                assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
            } finally {
                finishWriter.countDown();
            }
        } finally {
            jdbc.update("DELETE FROM seat_view_photo WHERE storage_path = ?", key);
        }
    }

    @Test
    void completedOrphanClaimRejectsLaterSeatViewCreation() {
        String key = "media/diary/7/seat-cleanup-first.webp";
        Long id = new TransactionTemplate(transactionManager).execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(7L).domain(MediaDomain.DIARY).status(MediaAssetStatus.READY)
                .objectKey(key).stagingObjectKey("staging/seat-cleanup-first")
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
        assertThat(claimService.claimUnlinkedMediaForCleanup(id, 7L, MediaDomain.DIARY, LocalDateTime.now().minusDays(1)))
                .isPresent();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                linkService.lockDiaryAssetsForSeatView(7L, java.util.List.of(key)))
                .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
    }

    @Test
    void protectedSeatViewAssetsDoNotFillTheOrphanCandidatePage() {
        String prefix = "media/diary/7/seat-page-";
        for (int i = 0; i < 3; i++) {
            assets.saveAndFlush(MediaAsset.builder().ownerUserId(7L).domain(MediaDomain.DIARY)
                    .status(MediaAssetStatus.READY).objectKey(prefix + i + ".webp")
                    .stagingObjectKey("staging/page-" + i).declaredContentType("image/webp")
                    .declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                    .createdAt(LocalDateTime.now().minusDays(4).plusMinutes(i))
                    .uploadExpiresAt(LocalDateTime.now().minusDays(1)).build());
        }
        for (int i = 0; i < 2; i++) {
            jdbc.update("INSERT INTO seat_view_photo (user_id, storage_path, source_type, user_selected, reward_granted, createdat, updatedat) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    7L, "synthetic-bucket/" + prefix + i + ".webp", "DIARY_UPLOAD", false, false, LocalDateTime.now(), LocalDateTime.now());
        }
        try {
            assertThat(assets.findUnlinkedAssetsOlderThan(MediaAssetStatus.READY,
                    LocalDateTime.now().minusDays(1), org.springframework.data.domain.PageRequest.of(0, 2)))
                    .extracting(MediaAsset::getObjectKey).containsExactly(prefix + "2.webp");
        } finally {
            jdbc.update("DELETE FROM seat_view_photo WHERE storage_path LIKE ?", "synthetic-bucket/" + prefix + "%");
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void linkedProfileRelativeDoesNotStarveOrphanPage(boolean linkParent) {
        var parent = assets.saveAndFlush(MediaAsset.builder().ownerUserId(7L).domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY).objectKey("media/profile/7/starvation-parent.webp")
                .stagingObjectKey("staging/starvation-parent").declaredContentType("image/webp")
                .declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(4)).uploadExpiresAt(LocalDateTime.now().minusDays(1)).build());
        var feed = assets.saveAndFlush(MediaAsset.builder().ownerUserId(7L).domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY).objectKey("media/profile-feed/7/starvation-feed.webp")
                .derivedFrom(parent).stagingObjectKey("staging/starvation-feed").declaredContentType("image/webp")
                .declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(3)).uploadExpiresAt(LocalDateTime.now().minusDays(1)).build());
        var linkedAsset = linkParent ? parent : feed;
        links.saveAndFlush(MediaAssetLink.builder().assetId(linkedAsset.getId()).asset(linkedAsset)
                .domain(MediaDomain.PROFILE).entityId(7L)
                .role(linkParent ? MediaLinkRole.PROFILE_PRIMARY : MediaLinkRole.PROFILE_FEED).build());
        assets.saveAndFlush(MediaAsset.builder().ownerUserId(7L).domain(MediaDomain.CHAT)
                .status(MediaAssetStatus.READY).objectKey("media/chat/7/real-orphan.webp")
                .stagingObjectKey("staging/real-orphan").declaredContentType("image/webp")
                .declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1)).build());

        assertThat(assets.findUnlinkedAssetsOlderThan(MediaAssetStatus.READY,
                LocalDateTime.now().minusDays(1), org.springframework.data.domain.PageRequest.of(0, 1)))
                .extracting(MediaAsset::getObjectKey).containsExactly("media/chat/7/real-orphan.webp");
    }

    @Test
    void failedSeatViewOrphanStorageDeletionKeepsRetryableTombstone() {
        String key = "media/seat-view/7/failing.webp";
        Long id = new TransactionTemplate(transactionManager).execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(7L).domain(MediaDomain.SEAT_VIEW).status(MediaAssetStatus.READY)
                .objectKey(key).stagingObjectKey("staging/failing")
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.error(new IllegalStateException("synthetic failure")));

        var report = uploadService.cleanupUnlinkedReadyAssets();
        MediaAsset preserved = assets.findById(id).orElseThrow();
        assertThat(report.errorCount()).isGreaterThanOrEqualTo(1);
        assertThat(preserved.getStatus()).isEqualTo(MediaAssetStatus.DELETED);
        assertThat(preserved.getObjectKey()).isEqualTo(key);
        assertThat(preserved.getStagingObjectKey()).isEqualTo("staging/failing");
        assertThat(preserved.getFinalizeToken()).isNotBlank();
        assertThat(preserved.getFinalizeLeaseUntil()).isNotNull();
    }

    @Test
    void orphanCleanupRejectsChangedOwnerSnapshot() {
        Long id = createReadyAsset(MediaDomain.CHAT, "media/chat/7/owner-check.webp",
                "media/staging/chat/7/61-owner-check.webp");
        LocalDateTime cutoff = LocalDateTime.now().plusDays(1);
        assertThat(claimService.claimUnlinkedMediaForCleanup(id, 8L, MediaDomain.CHAT, cutoff)).isEmpty();
        assertThat(claimService.claimUnlinkedMediaForCleanup(id, null, MediaDomain.CHAT, cutoff)).isEmpty();
        assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
    }

    @Test
    void chatReferenceWithoutLedgerLinkPreservesReadyAsset() {
        String key = "media/chat/7/shared-chat.webp";
        String bucket = "synthetic-chat";
        when(config.getCheerBucket()).thenReturn(bucket);
        Long id = createReadyAsset(MediaDomain.CHAT, key, "media/staging/chat/7/shared-chat.webp");
        String reference = bucket + "/" + key;
        jdbc.update("INSERT INTO chat_messages (party_id, sender_id, sender_name, message, image_url, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                999L, 7L, "Synthetic", "synthetic", reference, java.time.Instant.now());
        try {
            assertThat(claimService.claimUnlinkedMediaForCleanup(
                    id, 7L, MediaDomain.CHAT, LocalDateTime.now().plusDays(1))).isEmpty();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> uploadService.deleteUpload(7L, id))
                    .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
            MediaAsset preserved = assets.findById(id).orElseThrow();
            assertThat(preserved.getStatus()).isEqualTo(MediaAssetStatus.READY);
            assertThat(preserved.getFinalizeToken()).isNull();
            org.mockito.Mockito.verifyNoInteractions(storage);
        } finally {
            jdbc.update("DELETE FROM chat_messages WHERE image_url = ?", reference);
        }
    }

    @Test
    void protectedFirstPageDoesNotStarveAnUnreferencedAssetInTheNextPage() {
        String bucket = "synthetic-chat";
        String protectedKey = "media/chat/7/first-referenced.webp";
        String orphanKey = "media/chat/7/second-orphan.webp";
        Long protectedId = createReadyAsset(MediaDomain.CHAT, protectedKey, MediaAsset.CLEARED_STAGING_OBJECT_KEY);
        Long orphanId = createReadyAsset(MediaDomain.CHAT, orphanKey, MediaAsset.CLEARED_STAGING_OBJECT_KEY);
        String nextKey = "media/chat/7/third-orphan.webp";
        Long nextId = createReadyAsset(MediaDomain.CHAT, nextKey, MediaAsset.CLEARED_STAGING_OBJECT_KEY);
        // Use the same creation timestamp to exercise the ID tie-breaker at the page boundary.
        jdbc.update("UPDATE media_assets SET created_at = ? WHERE id IN (?, ?, ?)",
                LocalDateTime.now().minusDays(2), protectedId, orphanId, nextId);
        jdbc.update("INSERT INTO chat_messages (party_id, sender_id, sender_name, message, image_url, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                999L, 7L, "Synthetic", "synthetic", protectedKey, java.time.Instant.now());
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(1);
        when(storage.deleteChecked(bucket, orphanKey)).thenReturn(Mono.empty());
        when(storage.exists(bucket, orphanKey)).thenReturn(Mono.just(false));
        when(attemptCleanupService.cleanupForAsset(orphanId)).thenReturn(true);
        try {
            var report = uploadService.cleanupUnlinkedReadyAssets();

            assertThat(assets.findById(protectedId).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
            assertThat(assets.findById(orphanId).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.DELETED);
            assertThat(report.scannedCount()).isEqualTo(2);
            assertThat(report.deletedCount()).isEqualTo(1);
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteChecked(bucket, protectedKey);
            assertThat(assets.findById(nextId).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteChecked(bucket, nextKey);
        } finally {
            jdbc.update("DELETE FROM chat_messages WHERE image_url = ?", protectedKey);
        }
    }

    @Test
    void ownerlessReadyOrphanCanStillBeClaimedAndCleaned() {
        Long id = new TransactionTemplate(transactionManager).execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(null).domain(MediaDomain.CHAT).status(MediaAssetStatus.READY)
                .objectKey("media/chat/legacy/ownerless.webp").stagingObjectKey("media/staging/chat/7/61-ownerless.webp")
                .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getCheerBucket()).thenReturn("synthetic-chat");
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.empty());
        when(storage.exists(any(), any())).thenReturn(Mono.just(false));
        when(attemptCleanupService.cleanupForAsset(id)).thenReturn(true);

        uploadService.cleanupUnlinkedReadyAssets();

        assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.DELETED);
    }

    @ParameterizedTest
    @EnumSource(value = MediaDomain.class, names = {"DIARY", "CHAT"})
    void diaryAndChatLinkAfterCandidateSelectionPreventsDeletion(MediaDomain domain) throws Exception {
        String key = "media/" + domain.getPathSegment() + "/7/selection.webp";
        Long id = createReadyAsset(domain, key, "staging/selection");
        CountDownLatch selected = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            var result = assets.findUnlinkedAssetsOlderThan(invocation.getArgument(0), invocation.getArgument(1));
            selected.countDown();
            if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("selection timeout");
            return result;
        }).when(assets).findUnlinkedAssetsOlderThan(any(), any(), any(Pageable.class));
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cleanup = executor.submit(() -> uploadService.cleanupUnlinkedReadyAssets());
            try {
                assertThat(selected.await(5, TimeUnit.SECONDS)).isTrue();
                linkDomainAsset(domain, key);
            } finally {
                resume.countDown();
            }
            cleanup.get(10, TimeUnit.SECONDS);
        }
        assertThat(links.existsByAssetId(id)).isTrue();
        assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteChecked(any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = MediaDomain.class, names = {"DIARY", "CHAT"})
    void diaryAndChatOrphanClaimBlocksLinkDuringStorage(MediaDomain domain) throws Exception {
        String key = "media/" + domain.getPathSegment() + "/7/claim-first.webp";
        Long id = createReadyAsset(domain, key, "staging/claim-first");
        CountDownLatch storageStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getDiaryBucket()).thenReturn("synthetic-diary");
        when(config.getCheerBucket()).thenReturn("synthetic-chat");
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.fromRunnable(() -> {
            storageStarted.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("storage timeout");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }));
        when(storage.exists(any(), any())).thenReturn(Mono.just(false));
        when(attemptCleanupService.cleanupForAsset(id)).thenReturn(true);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cleanup = executor.submit(() -> uploadService.cleanupUnlinkedReadyAssets());
            try {
                assertThat(storageStarted.await(5, TimeUnit.SECONDS)).isTrue();
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> linkDomainAsset(domain, key))
                        .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
            } finally {
                release.countDown();
            }
            cleanup.get(10, TimeUnit.SECONDS);
        }
        assertThat(links.existsByAssetId(id)).isFalse();
        assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.DELETED);
    }

    @ParameterizedTest
    @EnumSource(value = MediaDomain.class, names = {"DIARY", "CHAT"})
    void diaryAndChatUploadDeletionClaimRejectsLinkedAsset(MediaDomain domain) {
        String key = "media/" + domain.getPathSegment() + "/7/linked-upload.webp";
        Long id = createReadyAsset(domain, key, "staging/linked-upload");
        linkDomainAsset(domain, key);
        MediaAsset asset = assets.findById(id).orElseThrow();
        assertThat(claimService.claimOwnedAssetForDeletion(asset, 7L)).isEmpty();
        assertThat(assets.findById(id).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
        assertThat(links.existsByAssetId(id)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = MediaDomain.class, names = {"DIARY", "CHAT"})
    void diaryAndChatStorageFailureKeepsRetryableTombstone(MediaDomain domain) {
        String key = "media/" + domain.getPathSegment() + "/7/failing.webp";
        Long id = createReadyAsset(domain, key, "staging/domain-failure");
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getDiaryBucket()).thenReturn("synthetic-diary");
        when(config.getCheerBucket()).thenReturn("synthetic-chat");
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.error(new IllegalStateException("synthetic failure")));

        var report = uploadService.cleanupUnlinkedReadyAssets();
        MediaAsset preserved = assets.findById(id).orElseThrow();
        assertThat(report.errorCount()).isGreaterThanOrEqualTo(1);
        assertThat(preserved.getStatus()).isEqualTo(MediaAssetStatus.DELETED);
        assertThat(preserved.getObjectKey()).isEqualTo(key);
        assertThat(preserved.getStagingObjectKey()).isEqualTo("staging/domain-failure");
        assertThat(preserved.getFinalizeToken()).isNotBlank();
    }

    @Test
    void profileAndFeedLinkedAfterOrphanSelectionMustBothSurvive() throws Exception {
        String primaryKey = "media/profile/7/selection.webp";
        Long[] ids = createProfilePair(primaryKey, "media/profile-feed/7/selection.webp");
        CountDownLatch selected = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            var result = assets.findUnlinkedAssetsOlderThan(invocation.getArgument(0), invocation.getArgument(1));
            selected.countDown();
            if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("selection timeout");
            return result;
        }).when(assets).findUnlinkedAssetsOlderThan(any(), any(), any(Pageable.class));
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getProfileBucket()).thenReturn("synthetic-profile");
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.empty());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cleanup = executor.submit(() -> uploadService.cleanupUnlinkedReadyAssets());
            try {
                assertThat(selected.await(5, TimeUnit.SECONDS)).isTrue();
                linkService.syncProfileLinks(7L, primaryKey);
            } finally {
                resume.countDown();
            }
            cleanup.get(10, TimeUnit.SECONDS);
        }
        assertThat(links.existsByAssetId(ids[0])).isTrue();
        assertThat(links.existsByAssetId(ids[1])).isTrue();
        assertThat(assets.findById(ids[0]).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
        assertThat(assets.findById(ids[1]).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteChecked(any(), any());
    }

    @Test
    void profileOrphanClaimPreventsLinkWhileStorageIsBlocked() throws Exception {
        String primaryKey = "media/profile/7/claim-first.webp";
        Long[] ids = createProfilePair(primaryKey, "media/profile-feed/7/claim-first.webp");
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getProfileBucket()).thenReturn("synthetic-profile");
        CountDownLatch storageStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.fromRunnable(() -> {
            storageStarted.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("storage timeout");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }));
        when(storage.exists(any(), any())).thenReturn(Mono.just(false));
        when(attemptCleanupService.cleanupForAsset(org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var cleanup = executor.submit(() -> uploadService.cleanupUnlinkedReadyAssets());
            try {
                assertThat(storageStarted.await(5, TimeUnit.SECONDS)).isTrue();
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> linkService.syncProfileLinks(7L, primaryKey))
                        .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
            } finally {
                release.countDown();
            }
            cleanup.get(10, TimeUnit.SECONDS);
        }
        assertThat(links.existsByAssetId(ids[0])).isFalse();
        assertThat(links.existsByAssetId(ids[1])).isFalse();
    }

    @Test
    void unlinkedFeedIsNotPurgedWhileItsPrimaryRemainsLinked() {
        Long[] ids = createProfilePair("media/profile/7/legacy.webp", "media/profile-feed/7/legacy.webp");
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            MediaAsset primary = assets.findById(ids[0]).orElseThrow();
            links.saveAndFlush(MediaAssetLink.builder().asset(primary).assetId(primary.getId())
                    .domain(MediaDomain.PROFILE).entityId(7L).role(MediaLinkRole.PROFILE_PRIMARY).build());
        });
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);

        uploadService.cleanupUnlinkedReadyAssets();

        assertThat(assets.findById(ids[1]).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).deleteChecked(any(), any());
    }

    @Test
    void unlinkedFeedCannotBeExplicitlyDeletedWhilePrimaryRemainsLinked() {
        Long[] ids = createProfilePair("media/profile/7/explicit.webp", "media/profile-feed/7/explicit.webp");
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            MediaAsset primary = assets.findById(ids[0]).orElseThrow();
            links.saveAndFlush(MediaAssetLink.builder().asset(primary).assetId(primary.getId())
                    .domain(MediaDomain.PROFILE).entityId(7L).role(MediaLinkRole.PROFILE_PRIMARY).build());
        });
        MediaAsset feed = assets.findById(ids[1]).orElseThrow();

        assertThat(claimService.claimOwnedAssetForDeletion(feed, 7L)).isEmpty();
        assertThat(assets.findById(ids[1]).orElseThrow().getStatus()).isEqualTo(MediaAssetStatus.READY);
    }

    @Test
    void feedCannotBeSelectedAfterItsPrimaryHasBeenClaimed() {
        String feedKey = "media/profile-feed/7/claimed-parent.webp";
        Long[] ids = createProfilePair("media/profile/7/claimed-parent.webp", feedKey);
        jdbc.update("UPDATE media_assets SET status = ? WHERE id = ?", "DELETED", ids[0]);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> linkService.syncProfileLinks(7L, feedKey))
                .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
        assertThat(links.existsByAssetId(ids[1])).isFalse();
    }

    @Test
    void failedProfileOrphanDeletionRetainsBothTombstonesAndKeys() {
        String primaryKey = "media/profile/7/failure.webp";
        String feedKey = "media/profile-feed/7/failure.webp";
        Long[] ids = createProfilePair(primaryKey, feedKey);
        when(config.getMediaOrphanRetentionHours()).thenReturn(24);
        when(config.getMediaCleanupBatchSize()).thenReturn(100);
        when(config.getProfileBucket()).thenReturn("synthetic-profile");
        when(storage.deleteChecked(any(), any())).thenReturn(Mono.error(new IllegalStateException("synthetic failure")));

        var report = uploadService.cleanupUnlinkedReadyAssets();

        assertThat(report.errorCount()).isEqualTo(2);
        MediaAsset primary = assets.findById(ids[0]).orElseThrow();
        MediaAsset feed = assets.findById(ids[1]).orElseThrow();
        assertThat(primary.getStatus()).isEqualTo(MediaAssetStatus.DELETED);
        assertThat(feed.getStatus()).isEqualTo(MediaAssetStatus.DELETED);
        assertThat(primary.getObjectKey()).isEqualTo(primaryKey);
        assertThat(feed.getObjectKey()).isEqualTo(feedKey);
        assertThat(primary.getFinalizeToken()).isNotBlank();
        assertThat(feed.getFinalizeToken()).isNotBlank();
    }

    private Long[] createProfilePair(String primaryKey, String feedKey) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            MediaAsset primary = assets.saveAndFlush(MediaAsset.builder()
                    .ownerUserId(7L).domain(MediaDomain.PROFILE).status(MediaAssetStatus.READY)
                    .objectKey(primaryKey).stagingObjectKey("staging/profile")
                    .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                    .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                    .build());
            MediaAsset feed = assets.saveAndFlush(MediaAsset.builder()
                    .ownerUserId(7L).domain(MediaDomain.PROFILE).status(MediaAssetStatus.READY)
                    .objectKey(feedKey).stagingObjectKey("staging/profile-feed")
                    .declaredContentType("image/webp").declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                    .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                    .derivedFrom(primary).build());
            return new Long[] {primary.getId(), feed.getId()};
        });
    }

    private Long createReadyAsset(MediaDomain domain, String key, String staging) {
        return new TransactionTemplate(transactionManager).execute(status -> assets.saveAndFlush(MediaAsset.builder()
                .ownerUserId(7L).domain(domain).status(MediaAssetStatus.READY)
                .objectKey(key).stagingObjectKey(staging).declaredContentType("image/webp")
                .declaredBytes(10L).declaredWidth(1).declaredHeight(1)
                .createdAt(LocalDateTime.now().minusDays(2)).uploadExpiresAt(LocalDateTime.now().minusDays(1))
                .build()).getId());
    }

    private void linkDomainAsset(MediaDomain domain, String key) {
        if (domain == MediaDomain.DIARY) linkService.syncDiaryLinks(501L, 7L, java.util.List.of(key));
        else linkService.syncChatLink(501L, 7L, key);
    }
}
