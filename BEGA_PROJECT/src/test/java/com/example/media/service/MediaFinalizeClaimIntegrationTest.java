package com.example.media.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.entity.MediaFinalizeAttemptStatus;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.repository.MediaFinalizeAttemptRepository;
import com.example.media.repository.MediaAssetLinkRepository;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import jakarta.persistence.EntityManager;
import org.springframework.data.domain.PageRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Mono;

@DataJpaTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:media_finalize_claim;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=10000",
    "spring.jpa.hibernate.ddl-auto=create-drop",
    "spring.flyway.enabled=false"
})
@Import({MediaFinalizeClaimService.class, MediaFinalizeAttemptCleanupService.class, MediaLinkService.class,
        MediaCleanupReferenceGuard.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MediaFinalizeClaimIntegrationTest {

    @Autowired
    private MediaAssetRepository mediaAssetRepository;

    @MockitoSpyBean
    private MediaFinalizeAttemptRepository finalizeAttemptRepository;

    @Autowired
    private MediaAssetLinkRepository links;

    @Autowired
    private MediaLinkService mediaLinks;

    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    @Autowired
    private MediaFinalizeClaimService finalizeClaimService;

    @Autowired
    private MediaFinalizeAttemptCleanupService attemptCleanupService;

    @MockitoBean
    private StorageStrategy storageStrategy;

    @MockitoBean
    private com.example.cheerboard.storage.config.StorageConfig storageConfig;

    @BeforeEach
    void clearAssets() {
        when(storageConfig.getCheerBucket()).thenReturn("synthetic-bucket");
        when(storageConfig.getDiaryBucket()).thenReturn("synthetic-bucket");
        when(storageConfig.getProfileBucket()).thenReturn("profile-bucket");
        links.deleteAll();
        finalizeAttemptRepository.deleteAll();
        mediaAssetRepository.deleteAll();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"pending", "cleanup", "historical-cleanup"})
    void profileFeedBackfillCanRetryAfterAnAbandonedDerivative(String state) throws Exception {
        var primary = mediaAssetRepository.saveAndFlush(MediaAsset.builder().ownerUserId(24L).domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY).objectKey("media/profile/24/existing.webp")
                .stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY).declaredContentType("image/webp")
                .declaredBytes(3L).declaredWidth(20).declaredHeight(20).uploadExpiresAt(LocalDateTime.now()).build());
        var pending = mediaAssetRepository.saveAndFlush(MediaAsset.builder().ownerUserId(24L).domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.PENDING).stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .declaredContentType("image/webp").declaredBytes(3L).declaredWidth(20).declaredHeight(20)
                .uploadExpiresAt(LocalDateTime.now()).derivedFrom(primary).build());
        var images = org.mockito.Mockito.mock(com.example.common.image.ImageUtil.class);
        byte[] source = {1, 2, 3};
        byte[] feed = {4, 5, 6};
        when(storageConfig.getProfileBucket()).thenReturn("profile-bucket");
        when(storageStrategy.download("profile-bucket", primary.getObjectKey()))
                .thenReturn(Mono.just(new com.example.cheerboard.storage.strategy.StoredObject(source, "image/webp")));
        when(images.processFeedProfileImage(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("media_backfill_profile_feed")))
                .thenReturn(new com.example.common.image.ImageUtil.ProcessedImage(feed, "image/webp", "webp"));
        when(images.getImageDimension(feed)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(5, 5));
        when(images.getImageDimension(source)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(20, 20));
        when(storageStrategy.uploadBytes(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("image/webp"),
                org.mockito.ArgumentMatchers.eq("profile-bucket"), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(3)));
        var service = new MediaMaintenanceService(mediaAssetRepository,
                org.mockito.Mockito.mock(com.example.auth.repository.UserRepository.class),
                org.mockito.Mockito.mock(com.example.BegaDiary.Repository.BegaDiaryRepository.class),
                org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceQuery.class), storageStrategy, storageConfig,
                org.mockito.Mockito.mock(com.example.profile.storage.service.ProfileImageService.class),
                org.mockito.Mockito.mock(com.example.cheerboard.storage.service.ImageService.class),
                org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceMaintenance.class), mediaLinks,
                org.mockito.Mockito.mock(MediaObjectKeyGuard.class), org.mockito.Mockito.mock(MediaUploadService.class),
                finalizeClaimService, attemptCleanupService, org.mockito.Mockito.mock(MediaBackfillReferenceCommitService.class), images);

        if (!"pending".equals(state)) {
            var abandoned = finalizeClaimService.claim(24L, pending.getId(), "profile-bucket").orElseThrow();
            LocalDateTime now = LocalDateTime.now();
            jdbc.update("UPDATE media_assets SET finalize_lease_until = ?, upload_expires_at = ? WHERE id = ?",
                    now.minusMinutes(1), now.minusDays(2), pending.getId());
            var expired = mediaAssetRepository.findById(pending.getId()).orElseThrow();
            var cleanup = finalizeClaimService.claimExpiredForCleanup(expired, now, now.minusDays(1)).orElseThrow();
            assertNotEquals(abandoned.token(), cleanup.token());
            jdbc.update("UPDATE media_assets SET finalize_lease_until = ? WHERE id = ?", now.minusMinutes(1), pending.getId());
            assertTrue(finalizeClaimService.claim(24L, pending.getId(), "profile-bucket").isEmpty());
            var retry = finalizeClaimService.claimExpiredForCleanup(
                    mediaAssetRepository.findById(pending.getId()).orElseThrow(), now, now.minusDays(1)).orElseThrow();
            assertTrue(finalizeClaimService.markExpiredCleanupComplete(retry));
            assertEquals(pending.getId(), mediaAssetRepository.findByDerivedFrom_Id(primary.getId()).orElseThrow().getId());
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "ensureProfileFeedAsset", primary))
                    .isInstanceOf(IllegalStateException.class);
            assertEquals(1, attemptCleanupService.cleanupDueAttempts(now.plusMinutes(1)));
            assertEquals(1, mediaAssetRepository.updateDeletedFinalizeVerification(
                    pending.getId(), retry.token(), now.minusMinutes(30), now.minusMinutes(1), now));
            var tombstone = mediaAssetRepository.findById(pending.getId()).orElseThrow();
            assertTrue(finalizeClaimService.clearDeletedTombstone(
                    finalizeClaimService.claimDeletedTombstoneForCleanup(tombstone, now).orElseThrow()));
            if ("historical-cleanup".equals(state)) {
                jdbc.update("UPDATE media_assets SET derived_from_asset_id = ? WHERE id = ?", primary.getId(), pending.getId());
            }
        }
        String key = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "ensureProfileFeedAsset", primary);

        var derivative = mediaAssetRepository.findByDerivedFrom_Id(primary.getId()).orElseThrow();
        assertEquals("pending".equals(state), pending.getId().equals(derivative.getId()));
        var attempt = finalizeAttemptRepository.findAll().stream()
                .filter(row -> row.getMediaAssetId().equals(derivative.getId())).findFirst().orElseThrow();
        assertEquals(MediaFinalizeAttemptStatus.PUBLISHED, attempt.getStatus());
        assertEquals(MediaAssetStatus.READY, derivative.getStatus());
        assertEquals(attempt.getObjectKey(), key);
        assertEquals("media/profile/24/existing.webp", mediaAssetRepository.findById(primary.getId()).orElseThrow().getObjectKey());
    }

    @Test
    void profileBackfillPublishesPrimaryAndFeedTogether() throws Exception {
        var images = org.mockito.Mockito.mock(com.example.common.image.ImageUtil.class);
        byte[] source = {1, 2, 3};
        byte[] primary = {4, 5, 6};
        byte[] feed = {7, 8, 9};
        when(storageConfig.getProfileBucket()).thenReturn("profile-bucket");
        when(storageStrategy.download("profile-bucket", "profiles/24/success.png"))
                .thenReturn(Mono.just(new com.example.cheerboard.storage.strategy.StoredObject(source, "image/png")));
        when(images.getImageDimension(source)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(20, 20));
        when(images.getImageDimension(primary)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(10, 10));
        when(images.getImageDimension(feed)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(5, 5));
        when(images.processProfileImage(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("media_backfill_profile")))
                .thenReturn(new com.example.common.image.ImageUtil.ProcessedImage(primary, "image/webp", "webp"));
        when(images.processFeedProfileImage(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("media_backfill_profile_feed")))
                .thenReturn(new com.example.common.image.ImageUtil.ProcessedImage(feed, "image/webp", "webp"));
        when(storageStrategy.uploadBytes(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("image/webp"),
                org.mockito.ArgumentMatchers.eq("profile-bucket"), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(3)));
        var service = new MediaMaintenanceService(mediaAssetRepository,
                org.mockito.Mockito.mock(com.example.auth.repository.UserRepository.class),
                org.mockito.Mockito.mock(com.example.BegaDiary.Repository.BegaDiaryRepository.class),
                org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceQuery.class), storageStrategy, storageConfig,
                org.mockito.Mockito.mock(com.example.profile.storage.service.ProfileImageService.class),
                org.mockito.Mockito.mock(com.example.cheerboard.storage.service.ImageService.class),
                org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceMaintenance.class), mediaLinks,
                org.mockito.Mockito.mock(MediaObjectKeyGuard.class), org.mockito.Mockito.mock(MediaUploadService.class),
                finalizeClaimService, attemptCleanupService, org.mockito.Mockito.mock(MediaBackfillReferenceCommitService.class), images);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "migrateLegacyProfileAsset", 24L, "profiles/24/success.png");

        var attempt = finalizeAttemptRepository.findAll().getFirst();
        assertEquals(MediaFinalizeAttemptStatus.PUBLISHED, attempt.getStatus());
        var primaryAsset = mediaAssetRepository.findById(attempt.getMediaAssetId()).orElseThrow();
        assertEquals(MediaAssetStatus.READY, primaryAsset.getStatus());
        assertEquals(attempt.getObjectKey(), primaryAsset.getObjectKey());
        var feedAsset = mediaAssetRepository.findByDerivedFrom_Id(primaryAsset.getId()).orElseThrow();
        assertEquals(MediaAssetStatus.READY, feedAsset.getStatus());
        assertEquals(attempt.getFeedObjectKey(), feedAsset.getObjectKey());
        assertEquals(MediaAsset.CLEARED_STAGING_OBJECT_KEY, primaryAsset.getStagingObjectKey());
    }

    @Test
    void backfillProcessLossLeavesAttemptDiscoverableForExpiredClaimCleanup() throws Exception {
        var query = org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceQuery.class);
        var maintenance = org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceMaintenance.class);
        var images = org.mockito.Mockito.mock(com.example.common.image.ImageUtil.class);
        var message = new com.example.media.service.port.ChatMediaReference(102L, 24L, "chat/24/crash.png");
        byte[] source = {1, 2, 3};
        byte[] output = {4, 5, 6};
        when(query.loadBatch(0, 100)).thenReturn(new com.example.media.service.port.ChatMediaReferenceBatch(List.of(message), false));
        when(maintenance.normalizeStoragePath("chat/24/crash.png")).thenReturn("chat/24/crash.png");
        when(storageConfig.getCheerBucket()).thenReturn("synthetic-bucket");
        when(storageStrategy.download("synthetic-bucket", "chat/24/crash.png"))
                .thenReturn(Mono.just(new com.example.cheerboard.storage.strategy.StoredObject(source, "image/png")));
        when(images.getImageDimension(source)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(20, 20));
        when(images.getImageDimension(output)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(10, 10));
        when(images.process(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("media_backfill_chat")))
                .thenReturn(new com.example.common.image.ImageUtil.ProcessedImage(output, "image/webp", "webp"));
        when(storageStrategy.uploadBytes(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new AssertionError("synthetic process loss after write"));
        var service = new MediaMaintenanceService(mediaAssetRepository,
                org.mockito.Mockito.mock(com.example.auth.repository.UserRepository.class),
                org.mockito.Mockito.mock(com.example.BegaDiary.Repository.BegaDiaryRepository.class), query,
                storageStrategy, storageConfig,
                org.mockito.Mockito.mock(com.example.profile.storage.service.ProfileImageService.class),
                org.mockito.Mockito.mock(com.example.cheerboard.storage.service.ImageService.class), maintenance,
                mediaLinks, org.mockito.Mockito.mock(MediaObjectKeyGuard.class),
                org.mockito.Mockito.mock(MediaUploadService.class), finalizeClaimService, attemptCleanupService, org.mockito.Mockito.mock(MediaBackfillReferenceCommitService.class), images);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.backfillExistingData(true, 100, List.of(MediaDomain.CHAT), false))
                .isInstanceOf(AssertionError.class);
        var attempt = finalizeAttemptRepository.findAll().getFirst();
        assertEquals(MediaFinalizeAttemptStatus.ACTIVE, attempt.getStatus());
        assertTrue(attempt.getObjectKey().contains(attempt.getAttemptId()));
        jdbc.update("UPDATE media_assets SET finalize_lease_until = ?, upload_expires_at = ? WHERE id = ?",
                LocalDateTime.now().minusHours(2), LocalDateTime.now().minusDays(2), attempt.getMediaAssetId());
        MediaAsset expired = mediaAssetRepository.findById(attempt.getMediaAssetId()).orElseThrow();
        assertTrue(finalizeClaimService.claimExpiredForCleanup(expired, LocalDateTime.now(), LocalDateTime.now().minusDays(1)).isPresent());
        assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED,
                finalizeAttemptRepository.findById(attempt.getAttemptId()).orElseThrow().getStatus());
    }

    @Test
    void profileBackfillPersistsBothKeysBeforeFirstUploadAndRetriesBothAfterFailure() throws Exception {
        var images = org.mockito.Mockito.mock(com.example.common.image.ImageUtil.class);
        byte[] source = {1, 2, 3};
        byte[] primary = {4, 5, 6};
        byte[] feed = {7, 8, 9};
        when(storageConfig.getProfileBucket()).thenReturn("profile-bucket");
        when(storageStrategy.download("profile-bucket", "profiles/24/legacy.png"))
                .thenReturn(Mono.just(new com.example.cheerboard.storage.strategy.StoredObject(source, "image/png")));
        when(images.getImageDimension(source)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(20, 20));
        when(images.getImageDimension(primary)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(10, 10));
        when(images.getImageDimension(feed)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(5, 5));
        when(images.processProfileImage(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("media_backfill_profile")))
                .thenReturn(new com.example.common.image.ImageUtil.ProcessedImage(primary, "image/webp", "webp"));
        when(images.processFeedProfileImage(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("media_backfill_profile_feed")))
                .thenReturn(new com.example.common.image.ImageUtil.ProcessedImage(feed, "image/webp", "webp"));
        when(storageStrategy.uploadBytes(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("image/webp"),
                org.mockito.ArgumentMatchers.eq("profile-bucket"), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> {
                    var attempt = finalizeAttemptRepository.findAll().getFirst();
                    assertTrue(attempt.getObjectKey().contains(attempt.getAttemptId()));
                    assertTrue(attempt.getFeedObjectKey().contains(attempt.getAttemptId()));
                    if (java.util.Arrays.equals((byte[]) inv.getArgument(0), feed)) {
                        return Mono.error(new IllegalStateException("synthetic feed failure"));
                    }
                    return Mono.just(inv.getArgument(3));
                });
        when(storageStrategy.deleteChecked(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Mono.error(new IllegalStateException("synthetic cleanup failure")));
        var service = new MediaMaintenanceService(mediaAssetRepository,
                org.mockito.Mockito.mock(com.example.auth.repository.UserRepository.class),
                org.mockito.Mockito.mock(com.example.BegaDiary.Repository.BegaDiaryRepository.class),
                org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceQuery.class), storageStrategy, storageConfig,
                org.mockito.Mockito.mock(com.example.profile.storage.service.ProfileImageService.class),
                org.mockito.Mockito.mock(com.example.cheerboard.storage.service.ImageService.class),
                org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceMaintenance.class), mediaLinks,
                org.mockito.Mockito.mock(MediaObjectKeyGuard.class), org.mockito.Mockito.mock(MediaUploadService.class),
                finalizeClaimService, attemptCleanupService, org.mockito.Mockito.mock(MediaBackfillReferenceCommitService.class), images);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "migrateLegacyProfileAsset", 24L, "profiles/24/legacy.png"))
                .isInstanceOf(IllegalStateException.class);
        var attempt = finalizeAttemptRepository.findAll().getFirst();
        assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED, attempt.getStatus());
        assertTrue(attempt.getObjectKey().contains(attempt.getAttemptId()));
        assertTrue(attempt.getFeedObjectKey().contains(attempt.getAttemptId()));
        assertEquals(MediaAssetStatus.PENDING, mediaAssetRepository.findById(attempt.getMediaAssetId()).orElseThrow().getStatus());
    }

    @Test
    void backfillFailureRetainsCommittedOutputKeyForRetry() throws Exception {
        var query = org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceQuery.class);
        var maintenance = org.mockito.Mockito.mock(com.example.media.service.port.ChatMediaReferenceMaintenance.class);
        var images = org.mockito.Mockito.mock(com.example.common.image.ImageUtil.class);
        var message = new com.example.media.service.port.ChatMediaReference(101L, 24L, "chat/24/legacy.png");
        byte[] source = {1, 2, 3};
        byte[] output = {4, 5, 6};
        when(query.loadBatch(0, 100)).thenReturn(new com.example.media.service.port.ChatMediaReferenceBatch(List.of(message), false));
        when(maintenance.normalizeStoragePath("chat/24/legacy.png")).thenReturn("chat/24/legacy.png");
        when(storageConfig.getCheerBucket()).thenReturn("synthetic-bucket");
        when(storageStrategy.download("synthetic-bucket", "chat/24/legacy.png"))
                .thenReturn(Mono.just(new com.example.cheerboard.storage.strategy.StoredObject(source, "image/png")));
        when(images.getImageDimension(source)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(20, 20));
        when(images.getImageDimension(output)).thenReturn(new com.example.common.image.ImageUtil.ImageDimension(10, 10));
        when(images.process(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("media_backfill_chat")))
                .thenReturn(new com.example.common.image.ImageUtil.ProcessedImage(output, "image/webp", "webp"));
        when(storageStrategy.uploadBytes(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("image/webp"),
                org.mockito.ArgumentMatchers.eq("synthetic-bucket"), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> {
                    var attempt = finalizeAttemptRepository.findAll().getFirst();
                    assertEquals(inv.getArgument(3), attempt.getObjectKey());
                    assertEquals(MediaFinalizeAttemptStatus.ACTIVE, attempt.getStatus());
                    return Mono.error(new IllegalStateException("synthetic upload failure"));
                });
        when(storageStrategy.deleteChecked(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Mono.error(new IllegalStateException("synthetic cleanup failure")));
        var service = new MediaMaintenanceService(mediaAssetRepository,
                org.mockito.Mockito.mock(com.example.auth.repository.UserRepository.class),
                org.mockito.Mockito.mock(com.example.BegaDiary.Repository.BegaDiaryRepository.class), query,
                storageStrategy, storageConfig,
                org.mockito.Mockito.mock(com.example.profile.storage.service.ProfileImageService.class),
                org.mockito.Mockito.mock(com.example.cheerboard.storage.service.ImageService.class), maintenance,
                mediaLinks, org.mockito.Mockito.mock(MediaObjectKeyGuard.class),
                org.mockito.Mockito.mock(MediaUploadService.class), finalizeClaimService, attemptCleanupService, org.mockito.Mockito.mock(MediaBackfillReferenceCommitService.class), images);

        var result = service.backfillExistingData(true, 100, List.of(MediaDomain.CHAT), false);

        assertEquals(1, result.domains().getFirst().manualReviewCount());
        var attempt = finalizeAttemptRepository.findAll().getFirst();
        assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED, attempt.getStatus());
        assertTrue(attempt.getObjectKey().startsWith("media/chat/24/"));
        assertTrue(attempt.getObjectKey().contains(attempt.getAttemptId()));
        assertEquals(MediaAssetStatus.PENDING, mediaAssetRepository.findById(attempt.getMediaAssetId()).orElseThrow().getStatus());
    }

    @Test
    void concurrentFinalizeClaimsAllowExactlyOneWorker() throws Exception {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Optional<MediaFinalizeClaimService.FinalizeClaim>> first = executor.submit(() -> {
                ready.countDown();
                start.await();
                return finalizeClaimService.claim(asset.getOwnerUserId(), asset.getId(), "media-profile");
            });
            Future<Optional<MediaFinalizeClaimService.FinalizeClaim>> second = executor.submit(() -> {
                ready.countDown();
                start.await();
                return finalizeClaimService.claim(asset.getOwnerUserId(), asset.getId(), "media-profile");
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<Optional<MediaFinalizeClaimService.FinalizeClaim>> claims = List.of(
                    first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));

            assertEquals(1, claims.stream().filter(Optional::isPresent).count());
            assertEquals(MediaAssetStatus.FINALIZING,
                    mediaAssetRepository.findById(asset.getId()).orElseThrow().getStatus());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void accountCleanupAndFinalizeReleaseUseTheSameLockOrder() throws Exception {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        var finalizeClaim = finalizeClaimService.claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        CountDownLatch ownerLocked = new CountDownLatch(1);
        CountDownLatch finishAccountClaim = new CountDownLatch(1);
        CountDownLatch releaseStarted = new CountDownLatch(1);
        AtomicLong ownerSession = new AtomicLong();
        AtomicLong releaseSession = new AtomicLong();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var account = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                ownerSession.set(((Number) entityManager.createNativeQuery("SELECT SESSION_ID()").getSingleResult()).longValue());
                mediaAssetRepository.findByIdForUpdate(asset.getId()).orElseThrow();
                ownerLocked.countDown();
                try {
                    if (!finishAccountClaim.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("release did not block");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return finalizeClaimService.claimOwnedAssetForAccountDeletion(asset, asset.getOwnerUserId());
            }));
            try {
                assertTrue(ownerLocked.await(20, TimeUnit.SECONDS));
                var release = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                    releaseSession.set(((Number) entityManager.createNativeQuery("SELECT SESSION_ID()").getSingleResult()).longValue());
                    releaseStarted.countDown();
                    finalizeClaimService.release(finalizeClaim);
                    return null;
                }));
                assertTrue(releaseStarted.await(20, TimeUnit.SECONDS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                Long blocker = null;
                while (System.nanoTime() < deadline) {
                    blocker = jdbc.query("SELECT BLOCKER_ID FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID = ?",
                            rs -> rs.next() && rs.getObject(1) != null ? ((Number) rs.getObject(1)).longValue() : null,
                            releaseSession.get());
                    if (blocker != null && blocker == ownerSession.get()) break;
                    Thread.sleep(10);
                }
                assertEquals(Long.valueOf(ownerSession.get()), blocker);
                finishAccountClaim.countDown();
                assertTrue(account.get(30, TimeUnit.SECONDS).isPresent());
                release.get(30, TimeUnit.SECONDS);
                assertEquals(MediaAssetStatus.DELETED, mediaAssetRepository.findById(asset.getId()).orElseThrow().getStatus());
            } finally {
                finishAccountClaim.countDown();
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void expiredClaimCanBeReplacedAndLateWorkerIsFencedOut(boolean attemptCleanupRequested) {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        MediaFinalizeClaimService.FinalizeClaim stale = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        assertTrue(finalizeClaimService.recordObjectKeys(stale, "attempt/stale.webp", null));
        if (attemptCleanupRequested) {
            assertTrue(finalizeClaimService.markAttemptCleanupRequired(stale));
        }
        MediaAsset expiredClaim = mediaAssetRepository.findById(asset.getId()).orElseThrow();
        expiredClaim.setFinalizeLeaseUntil(LocalDateTime.now().minusSeconds(1));
        mediaAssetRepository.saveAndFlush(expiredClaim);

        MediaFinalizeClaimService.FinalizeClaim current = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        assertNotEquals(stale.token(), current.token());
        assertEquals("attempt/stale.webp", current.asset().getFinalizeObjectKey());

        MediaFinalizeClaimService.FinalizedObject staleObject = new MediaFinalizeClaimService.FinalizedObject(
                "attempt/stale.webp", "image/webp", 12, 10, 10);
        MediaFinalizeClaimService.FinalizedObject currentObject = new MediaFinalizeClaimService.FinalizedObject(
                "attempt/current.webp", "image/webp", 14, 12, 12);
        assertTrue(finalizeClaimService.complete(
                stale, staleObject, null).isEmpty());

        MediaAsset completed = finalizeClaimService.complete(current, currentObject, null).orElseThrow();

        assertEquals(MediaAssetStatus.READY, completed.getStatus());
        assertEquals("attempt/current.webp", completed.getObjectKey());
        assertNull(completed.getFinalizeToken());
        assertNull(completed.getFinalizeObjectKey());
    }

    @Test
    void profileFinalizeCommitsPrimaryAndFeedDerivativeTogether() {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        MediaFinalizeClaimService.FinalizeClaim claim = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        String primaryKey = "media/profile/7/" + asset.getId() + "/primary.webp";
        String feedKey = "media/profile-feed/7/" + asset.getId() + "/feed.webp";
        assertTrue(finalizeClaimService.recordObjectKeys(claim, primaryKey, feedKey));

        MediaAsset completed = finalizeClaimService.complete(
                        claim,
                        new MediaFinalizeClaimService.FinalizedObject(primaryKey, "image/webp", 14, 12, 12),
                        new MediaFinalizeClaimService.FinalizedObject(feedKey, "image/webp", 5, 5, 5))
                .orElseThrow();

        MediaAsset feed = mediaAssetRepository.findByDerivedFrom_Id(asset.getId()).orElseThrow();
        assertEquals(MediaAssetStatus.READY, completed.getStatus());
        assertEquals(primaryKey, completed.getObjectKey());
        assertEquals(MediaAssetStatus.READY, feed.getStatus());
        assertEquals(feedKey, feed.getObjectKey());
        assertEquals(asset.getId(), feed.getDerivedFrom().getId());
        assertNull(completed.getFinalizeToken());
        assertNull(completed.getFinalizeObjectKey());
    }

    @Test
    void accountDeletionClaimFencesFinalizeAndRetainsKeysThroughUploadExpiry() {
        MediaAsset pendingAsset = pendingAsset();
        pendingAsset.setUploadExpiresAt(LocalDateTime.now().plusHours(2));
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset);
        MediaFinalizeClaimService.FinalizeClaim worker = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        assertTrue(finalizeClaimService.recordObjectKeys(
                worker, "attempt/primary.webp", "attempt/feed.webp"));

        MediaFinalizeClaimService.FinalizeCleanupClaim deletion = finalizeClaimService
                .claimOwnedAssetForAccountDeletion(asset, asset.getOwnerUserId())
                .orElseThrow();
        MediaAsset tombstone = mediaAssetRepository.findById(asset.getId()).orElseThrow();
        assertEquals(MediaAssetStatus.DELETED, tombstone.getStatus());
        assertNull(tombstone.getOwnerUserId());
        assertNull(tombstone.getOriginalFileName());
        assertEquals("media/staging/profile/7/avatar.png", tombstone.getStagingObjectKey());
        assertEquals("attempt/primary.webp", tombstone.getFinalizeObjectKey());
        assertEquals("attempt/feed.webp", tombstone.getFinalizeFeedObjectKey());
        assertTrue(tombstone.getFinalizeLeaseUntil().isAfter(tombstone.getUploadExpiresAt()));

        assertTrue(finalizeClaimService.complete(
                worker,
                new MediaFinalizeClaimService.FinalizedObject("attempt/primary.webp", "image/webp", 10, 10, 10),
                null).isEmpty());
        assertFalse(finalizeClaimService.clearDeletedTombstone(deletion));

        LocalDateTime now = LocalDateTime.now();
        assertEquals(1, mediaAssetRepository.updateDeletedFinalizeVerification(
                asset.getId(), deletion.token(), now.minusMinutes(16), now.minusSeconds(1), now));
        MediaAsset expiredTombstone = mediaAssetRepository.findById(asset.getId()).orElseThrow();
        MediaFinalizeClaimService.FinalizeCleanupClaim cleanup = finalizeClaimService
                .claimDeletedTombstoneForCleanup(expiredTombstone, now)
                .orElseThrow();
        assertEquals("attempt/primary.webp", cleanup.asset().getFinalizeObjectKey());
        assertTrue(finalizeClaimService.clearDeletedTombstone(cleanup));

        MediaAsset cleaned = mediaAssetRepository.findById(asset.getId()).orElseThrow();
        assertEquals(MediaAssetStatus.DELETED, cleaned.getStatus());
        assertNull(cleaned.getFinalizeToken());
        assertNull(cleaned.getFinalizeObjectKey());
        assertNull(cleaned.getObjectKey());
        assertEquals(MediaAsset.CLEARED_STAGING_OBJECT_KEY, cleaned.getStagingObjectKey());
    }

    @Test
    void cheerPurgePendingAssetCannotBeClaimedByAccountOrUploadDeletion() {
        MediaAsset asset = pendingAsset();
        asset.setStatus(MediaAssetStatus.CHEER_PURGE_PENDING);
        asset.setObjectKey("media/cheer/7/synthetic.webp");
        asset = mediaAssetRepository.saveAndFlush(asset);
        Long id = asset.getId();
        Long owner = asset.getOwnerUserId();

        assertTrue(finalizeClaimService.claimOwnedAssetForAccountDeletion(asset, owner).isEmpty());
        assertTrue(finalizeClaimService.claimOwnedAssetForDeletion(asset, owner).isEmpty());
        MediaAsset preserved = mediaAssetRepository.findById(id).orElseThrow();
        assertEquals(MediaAssetStatus.CHEER_PURGE_PENDING, preserved.getStatus());
        assertEquals(owner, preserved.getOwnerUserId());
        assertEquals("media/cheer/7/synthetic.webp", preserved.getObjectKey());
    }

    @Test
    void cheerUploadDeletionCannotClaimAnAlreadyLinkedAsset() {
        MediaAsset asset = pendingAsset();
        asset.setDomain(MediaDomain.CHEER);
        asset.setStatus(MediaAssetStatus.READY);
        asset.setObjectKey("media/cheer/7/linked.webp");
        asset = mediaAssetRepository.saveAndFlush(asset);
        mediaLinks.syncCheerLinks(123L, 7L, List.of(asset.getObjectKey()));

        assertTrue(finalizeClaimService.claimOwnedAssetForDeletion(asset, 7L).isEmpty());
        assertEquals(MediaAssetStatus.READY, mediaAssetRepository.findById(asset.getId()).orElseThrow().getStatus());
        assertTrue(links.existsByAssetId(asset.getId()));
    }

    @Test
    void seatViewUploadDeletionCannotClaimAnAlreadyLinkedAsset() {
        MediaAsset asset = pendingAsset();
        asset.setDomain(MediaDomain.SEAT_VIEW);
        asset.setStatus(MediaAssetStatus.READY);
        asset.setObjectKey("media/seat-view/7/linked.webp");
        asset = mediaAssetRepository.saveAndFlush(asset);
        mediaLinks.linkSeatViewAsset(7L, asset.getObjectKey(), 123L);
        assertTrue(finalizeClaimService.claimOwnedAssetForDeletion(asset, 7L).isEmpty());
        assertEquals(MediaAssetStatus.READY, mediaAssetRepository.findById(asset.getId()).orElseThrow().getStatus());
        assertTrue(links.existsByAssetId(asset.getId()));
    }

    @Test
    void cheerLinkCannotBeCreatedAfterUploadDeletionClaim() {
        MediaAsset asset = pendingAsset();
        asset.setDomain(MediaDomain.CHEER);
        asset.setStatus(MediaAssetStatus.READY);
        asset.setObjectKey("media/cheer/7/deletion-first.webp");
        MediaAsset saved = mediaAssetRepository.saveAndFlush(asset);
        assertTrue(finalizeClaimService.claimOwnedAssetForDeletion(saved, 7L).isPresent());
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                mediaLinks.syncCheerLinks(123L, 7L, List.of(saved.getObjectKey())))
                .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
        assertFalse(links.existsByAssetId(saved.getId()));
    }

    @Test
    void uploadDeletionWaitsForCheerLinkCommitBeforeCheckingLink() throws Exception {
        MediaAsset asset = pendingAsset();
        asset.setDomain(MediaDomain.CHEER);
        asset.setStatus(MediaAssetStatus.READY);
        asset.setObjectKey("media/cheer/7/claim-race.webp");
        MediaAsset saved = mediaAssetRepository.saveAndFlush(asset);
        CountDownLatch linked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch claimStarted = new CountDownLatch(1);
        AtomicLong writerSession = new AtomicLong();
        AtomicLong claimSession = new AtomicLong();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var writer = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                writerSession.set(((Number) entityManager.createNativeQuery("SELECT SESSION_ID()").getSingleResult()).longValue());
                mediaLinks.syncCheerLinks(123L, 7L, List.of(saved.getObjectKey()));
                linked.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("release timeout");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            }));
            try {
                assertTrue(linked.await(5, TimeUnit.SECONDS));
                var claim = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                    claimSession.set(((Number) entityManager.createNativeQuery("SELECT SESSION_ID()").getSingleResult()).longValue());
                    claimStarted.countDown();
                    return finalizeClaimService.claimOwnedAssetForDeletion(saved, 7L);
                }));
                assertTrue(claimStarted.await(5, TimeUnit.SECONDS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                Long blocker = null;
                while (System.nanoTime() < deadline) {
                    blocker = jdbc.query("SELECT BLOCKER_ID FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID = ?",
                            rs -> rs.next() && rs.getObject(1) != null ? ((Number) rs.getObject(1)).longValue() : null,
                            claimSession.get());
                    if (blocker != null && blocker == writerSession.get()) break;
                    Thread.sleep(10);
                }
                assertEquals(Long.valueOf(writerSession.get()), blocker);
                release.countDown();
                writer.get(10, TimeUnit.SECONDS);
                assertTrue(claim.get(10, TimeUnit.SECONDS).isEmpty());
            } finally {
                release.countDown();
            }
        }
        assertEquals(MediaAssetStatus.READY, mediaAssetRepository.findById(saved.getId()).orElseThrow().getStatus());
        assertTrue(links.existsByAssetId(saved.getId()));
    }

    @Test
    void supersededFinalizeAttemptKeepsItsObjectKeysInAppendOnlyLedger() {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        MediaFinalizeClaimService.FinalizeClaim first = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        assertTrue(finalizeClaimService.recordObjectKeys(first, "attempt/first.webp", "attempt/first-feed.webp"));

        MediaAsset claimedAsset = mediaAssetRepository.findById(asset.getId()).orElseThrow();
        claimedAsset.setFinalizeLeaseUntil(LocalDateTime.now().minusSeconds(1));
        mediaAssetRepository.saveAndFlush(claimedAsset);

        MediaFinalizeClaimService.FinalizeClaim second = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();

        var priorAttempt = finalizeAttemptRepository.findById(first.token()).orElseThrow();
        var currentAttempt = finalizeAttemptRepository.findById(second.token()).orElseThrow();
        assertEquals("attempt/first.webp", priorAttempt.getObjectKey());
        assertEquals("attempt/first-feed.webp", priorAttempt.getFeedObjectKey());
        assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED, priorAttempt.getStatus());
        assertEquals(MediaFinalizeAttemptStatus.ACTIVE, currentAttempt.getStatus());
        assertNotEquals(first.token(), second.token());
    }

    @Test
    void delayedPutIsReconciledByRecurringCleanupWithoutLosingAttemptKey() {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        MediaFinalizeClaimService.FinalizeClaim attempt = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        String objectKey = "attempt/delayed.webp";
        assertTrue(finalizeClaimService.recordObjectKeys(attempt, objectKey, null));
        assertTrue(finalizeClaimService.markAttemptCleanupRequired(attempt));

        Set<String> objects = new HashSet<>();
        when(storageStrategy.deleteChecked("media-profile", objectKey))
                .thenAnswer(invocation -> Mono.fromRunnable(() -> objects.remove(objectKey)));
        when(storageStrategy.exists("media-profile", objectKey))
                .thenAnswer(invocation -> Mono.just(objects.contains(objectKey)));

        LocalDateTime firstCleanupAt = LocalDateTime.now().plusSeconds(2).truncatedTo(ChronoUnit.MICROS);
        assertEquals(1, attemptCleanupService.cleanupDueAttempts(firstCleanupAt));
        var cleanedAttempt = finalizeAttemptRepository.findById(attempt.token()).orElseThrow();
        assertEquals(MediaFinalizeAttemptStatus.CLEANED, cleanedAttempt.getStatus());
        assertEquals(objectKey, cleanedAttempt.getObjectKey());

        objects.add(objectKey);
        assertEquals(1, attemptCleanupService.cleanupDueAttempts(firstCleanupAt.plusDays(1)));
        assertFalse(objects.contains(objectKey));
        assertEquals(objectKey,
                finalizeAttemptRepository.findById(attempt.token()).orElseThrow().getObjectKey());
    }

    @Test
    void expiredFinalizeCleanupOrderingRotatesPastRecentlyRetriedAssets() {
        LocalDateTime now = LocalDateTime.now();
        MediaAsset recentlyRetried = pendingAsset();
        recentlyRetried.setStatus(MediaAssetStatus.FINALIZING);
        recentlyRetried.setFinalizeToken("retry-token");
        recentlyRetried.setFinalizeLeaseUntil(now.plusMinutes(15));
        recentlyRetried.setUploadExpiresAt(now.minusDays(4));
        MediaAsset waiting = pendingAsset();
        waiting.setStatus(MediaAssetStatus.FINALIZING);
        waiting.setFinalizeToken("waiting-token");
        waiting.setFinalizeLeaseUntil(now.minusHours(1));
        waiting.setUploadExpiresAt(now.minusDays(3));
        mediaAssetRepository.saveAllAndFlush(List.of(recentlyRetried, waiting));

        List<MediaAsset> due = mediaAssetRepository
                .findByStatusAndFinalizeLeaseUntilBeforeAndUploadExpiresAtBeforeOrderByFinalizeLeaseUntilAscUploadExpiresAtAscIdAsc(
                        MediaAssetStatus.FINALIZING,
                        now.plusMinutes(16),
                        now.minusDays(1),
                        PageRequest.of(0, 1));

        assertEquals(1, due.size());
        assertEquals(waiting.getId(), due.getFirst().getId());
    }

    @Test
    void readyStagingKeyCannotBeSelectedOrClearedBeforeUploadQuiescence() {
        LocalDateTime now = LocalDateTime.now();
        MediaAsset asset = pendingAsset();
        asset.setStatus(MediaAssetStatus.READY);
        asset.setObjectKey("media/profile/7/ready.webp");
        asset.setUploadExpiresAt(now.minusMinutes(14));
        MediaAsset ready = mediaAssetRepository.saveAndFlush(asset);

        List<MediaAsset> tooEarly = mediaAssetRepository
                .findByStatusAndStagingObjectKeyIsNotNullAndStagingObjectKeyNotAndUploadExpiresAtBeforeAndIdGreaterThanOrderByIdAsc(
                        MediaAssetStatus.READY,
                        MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                        now.minusMinutes(15),
                        0L,
                        PageRequest.of(0, 10));
        int clearedTooEarly = mediaAssetRepository.clearReadyStagingObjectKey(
                ready.getId(),
                ready.getStagingObjectKey(),
                MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                now,
                now.minusMinutes(15));

        assertTrue(tooEarly.isEmpty());
        assertEquals(0, clearedTooEarly);

        LocalDateTime afterGrace = now.plusMinutes(2);
        List<MediaAsset> eligible = mediaAssetRepository
                .findByStatusAndStagingObjectKeyIsNotNullAndStagingObjectKeyNotAndUploadExpiresAtBeforeAndIdGreaterThanOrderByIdAsc(
                        MediaAssetStatus.READY,
                        MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                        afterGrace.minusMinutes(15),
                        0L,
                        PageRequest.of(0, 10));

        assertEquals(List.of(ready.getId()), eligible.stream().map(MediaAsset::getId).toList());
        assertEquals(1, mediaAssetRepository.clearReadyStagingObjectKey(
                ready.getId(),
                ready.getStagingObjectKey(),
                MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                afterGrace,
                afterGrace.minusMinutes(15)));
        assertEquals(MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                mediaAssetRepository.findById(ready.getId()).orElseThrow().getStagingObjectKey());
    }

    @Test
    void readyStagingClearRejectsRowsChangedAfterCleanupSelection() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime eligibleBefore = now.minusMinutes(15);

        MediaAsset keyChanged = readyAsset(now.minusHours(1));
        MediaAsset statusChanged = readyAsset(now.minusHours(1));
        MediaAsset expiryExtended = readyAsset(now.minusHours(1));
        mediaAssetRepository.saveAllAndFlush(List.of(keyChanged, statusChanged, expiryExtended));
        String expectedKey = keyChanged.getStagingObjectKey();
        String expectedExpiryKey = expiryExtended.getStagingObjectKey();
        keyChanged.setStagingObjectKey("media/staging/profile/7/replaced.png");
        statusChanged.setStatus(MediaAssetStatus.DELETED);
        expiryExtended.setUploadExpiresAt(now.plusHours(1));
        mediaAssetRepository.saveAllAndFlush(List.of(keyChanged, statusChanged, expiryExtended));

        assertEquals(0, mediaAssetRepository.clearReadyStagingObjectKey(
                keyChanged.getId(), expectedKey, MediaAsset.CLEARED_STAGING_OBJECT_KEY, now, eligibleBefore));
        assertEquals(0, mediaAssetRepository.clearReadyStagingObjectKey(
                statusChanged.getId(),
                statusChanged.getStagingObjectKey(),
                MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                now,
                eligibleBefore));
        assertEquals(0, mediaAssetRepository.clearReadyStagingObjectKey(
                expiryExtended.getId(),
                expiryExtended.getStagingObjectKey(),
                MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                now,
                eligibleBefore));

        assertEquals("media/staging/profile/7/replaced.png",
                mediaAssetRepository.findById(keyChanged.getId()).orElseThrow().getStagingObjectKey());
        assertEquals(MediaAssetStatus.DELETED,
                mediaAssetRepository.findById(statusChanged.getId()).orElseThrow().getStatus());
        assertEquals(expectedExpiryKey,
                mediaAssetRepository.findById(expiryExtended.getId()).orElseThrow().getStagingObjectKey());
    }

    private MediaAsset readyAsset(LocalDateTime uploadExpiresAt) {
        return MediaAsset.builder()
                .ownerUserId(7L)
                .domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.READY)
                .originalFileName("avatar.png")
                .declaredContentType("image/png")
                .declaredBytes(64L)
                .declaredWidth(16)
                .declaredHeight(16)
                .stagingObjectKey("media/staging/profile/7/pending.png")
                .objectKey("media/profile/7/ready.webp")
                .uploadExpiresAt(uploadExpiresAt)
                .build();
    }

    @Test
    void failedAttemptCleanupIsRetryableWithBackoff() {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        MediaFinalizeClaimService.FinalizeClaim attempt = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        String objectKey = "attempt/retry.webp";
        assertTrue(finalizeClaimService.recordObjectKeys(attempt, objectKey, null));
        assertTrue(finalizeClaimService.markAttemptCleanupRequired(attempt));
        when(storageStrategy.deleteChecked("media-profile", objectKey))
                .thenReturn(Mono.error(new IllegalStateException("temporary storage failure")));

        LocalDateTime cleanupAt = LocalDateTime.now().plusSeconds(2);
        assertEquals(1, attemptCleanupService.cleanupDueAttempts(cleanupAt));

        var retriedAttempt = finalizeAttemptRepository.findById(attempt.token()).orElseThrow();
        assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED, retriedAttempt.getStatus());
        assertEquals(1, retriedAttempt.getCleanupAttemptCount());
        assertTrue(retriedAttempt.getNextCleanupAt().isAfter(cleanupAt.plusMinutes(14)));
        assertEquals(0, attemptCleanupService.cleanupDueAttempts(cleanupAt));
        verify(storageStrategy).deleteChecked("media-profile", objectKey);
    }

    @Test
    void concurrentAttemptCleanupClaimsAllowExactlyOneWorker() throws Exception {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        MediaFinalizeClaimService.FinalizeClaim attempt = finalizeClaimService
                .claim(asset.getOwnerUserId(), asset.getId(), "media-profile")
                .orElseThrow();
        assertTrue(finalizeClaimService.recordObjectKeys(attempt, "attempt/concurrent.webp", null));
        assertTrue(finalizeClaimService.markAttemptCleanupRequired(attempt));

        LocalDateTime now = LocalDateTime.now().plusSeconds(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Optional<MediaFinalizeClaimService.FinalizeAttemptCleanupClaim>> first = executor.submit(() -> {
                ready.countDown();
                start.await();
                return finalizeClaimService.claimDueAttemptCleanup(attempt.token(), now);
            });
            Future<Optional<MediaFinalizeClaimService.FinalizeAttemptCleanupClaim>> second = executor.submit(() -> {
                ready.countDown();
                start.await();
                return finalizeClaimService.claimDueAttemptCleanup(attempt.token(), now);
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            List<Optional<MediaFinalizeClaimService.FinalizeAttemptCleanupClaim>> claims = List.of(
                    first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));

            assertEquals(1, claims.stream().filter(Optional::isPresent).count());
            assertEquals(MediaFinalizeAttemptStatus.CLEANUP_PROCESSING,
                    finalizeAttemptRepository.findById(attempt.token()).orElseThrow().getStatus());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void expiredCleanupClaimIncludesOutputsRecordedAfterCandidateWasRead() {
        MediaAsset saved = mediaAssetRepository.saveAndFlush(pendingAsset());
        var finalize = finalizeClaimService.claim(saved.getOwnerUserId(), saved.getId(), "profile-bucket").orElseThrow();
        MediaAsset snapshot = mediaAssetRepository.findById(saved.getId()).orElseThrow();
        assertNull(snapshot.getFinalizeObjectKey());
        assertTrue(finalizeClaimService.recordObjectKeys(
                finalize, "media/profile/7/latest.webp", "media/profile-feed/7/latest.webp"));
        LocalDateTime cleanupTime = LocalDateTime.now().plusDays(3);

        var cleanup = finalizeClaimService.claimExpiredForCleanup(snapshot, cleanupTime, cleanupTime.minusDays(1))
                .orElseThrow();

        assertEquals("media/profile/7/latest.webp", cleanup.asset().getFinalizeObjectKey());
        assertEquals("media/profile-feed/7/latest.webp", cleanup.asset().getFinalizeFeedObjectKey());
        assertEquals(cleanup.token(), cleanup.asset().getFinalizeToken());
        assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED,
                finalizeAttemptRepository.findById(finalize.token()).orElseThrow().getStatus());
    }

    @Test
    void expiredCleanupReservationCanOnlyBeReclaimedByCleanup() {
        LocalDateTime now = LocalDateTime.now();
        MediaAsset asset = pendingAsset();
        asset.setUploadExpiresAt(now.minusDays(2));
        MediaAsset saved = mediaAssetRepository.saveAndFlush(asset);
        var firstCleanup = finalizeClaimService.claimExpiredPendingForCleanup(saved, now, now.minusDays(1))
                .orElseThrow();
        jdbc.update("UPDATE media_assets SET finalize_lease_until = ? WHERE id = ?", now.minusMinutes(1), saved.getId());
        MediaAsset expired = mediaAssetRepository.findById(saved.getId()).orElseThrow();

        assertTrue(finalizeClaimService.claim(saved.getOwnerUserId(), saved.getId(), "profile-bucket").isEmpty());
        assertEquals(firstCleanup.token(), mediaAssetRepository.findById(saved.getId()).orElseThrow().getFinalizeToken());
        var retry = finalizeClaimService.claimExpiredForCleanup(expired, now, now.minusDays(1)).orElseThrow();
        assertFalse(finalizeClaimService.markExpiredCleanupComplete(firstCleanup));
        assertTrue(finalizeClaimService.markExpiredCleanupComplete(retry));
        assertEquals(MediaAssetStatus.DELETED, mediaAssetRepository.findById(saved.getId()).orElseThrow().getStatus());
    }

    @Test
    void assetCleanupDoesNotSkipAttemptsWhenAnotherWorkerShrinksTheFirstPage() {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        LocalDateTime now = LocalDateTime.now().minusMinutes(1);
        String bucket = "profile-bucket";
        String lastKey = "attempt/page-100.webp";
        for (int i = 0; i <= 100; i++) {
            String id = "cleanup-%03d".formatted(i);
            jdbc.update("""
                    INSERT INTO media_finalize_attempts
                    (attempt_id, media_asset_id, media_domain, bucket_name, object_key, state,
                     next_cleanup_at, cleanup_attempt_count, created_at, updated_at)
                    VALUES (?, ?, 'PROFILE', ?, ?, 'CLEANUP_REQUIRED', ?, 0, ?, ?)
                    """, id, asset.getId(), bucket, "attempt/page-%03d.webp".formatted(i), now, now, now);
        }
        when(storageStrategy.deleteChecked(org.mockito.ArgumentMatchers.eq(bucket), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(invocation -> {
                    if ("attempt/page-000.webp".equals(invocation.getArgument(1))) {
                        jdbc.update("""
                                UPDATE media_finalize_attempts
                                   SET state = 'CLEANUP_PROCESSING', cleanup_lease_until = ?
                                 WHERE media_asset_id = ? AND attempt_id > 'cleanup-000' AND attempt_id < 'cleanup-100'
                                """, now.plusHours(1), asset.getId());
                    }
                    return Mono.empty();
                });
        when(storageStrategy.exists(org.mockito.ArgumentMatchers.eq(bucket), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Mono.just(false));

        assertFalse(attemptCleanupService.cleanupForAsset(asset.getId()));

        org.mockito.Mockito.verify(storageStrategy).deleteChecked(bucket, lastKey);
        assertEquals(MediaFinalizeAttemptStatus.CLEANED,
                finalizeAttemptRepository.findById("cleanup-100").orElseThrow().getStatus());
    }

    @Test
    void slowBatchUsesEachAttemptsOwnClaimAndFinishTimes() {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        LocalDateTime start = LocalDateTime.now().withNano(0);
        var clock = new java.util.concurrent.atomic.AtomicReference<>(start);
        String bucket = "profile-bucket";
        for (String id : List.of("slow-first", "slow-second")) {
            jdbc.update("""
                    INSERT INTO media_finalize_attempts
                    (attempt_id, media_asset_id, media_domain, bucket_name, object_key, state,
                     next_cleanup_at, cleanup_attempt_count, created_at, updated_at)
                    VALUES (?, ?, 'PROFILE', ?, ?, 'CLEANUP_REQUIRED', ?, 0, ?, ?)
                    """, id, asset.getId(), bucket, "attempt/" + id + ".webp", start.minusSeconds(1), start, start);
        }
        when(storageStrategy.deleteChecked(bucket, "attempt/slow-first.webp")).thenAnswer(invocation -> {
            clock.set(start.plusMinutes(20));
            return Mono.error(new IllegalStateException("synthetic storage timeout"));
        });
        when(storageStrategy.deleteChecked(bucket, "attempt/slow-second.webp")).thenAnswer(invocation -> {
            var claimed = finalizeAttemptRepository.findById("slow-second").orElseThrow();
            assertTrue(claimed.getCleanupLeaseUntil().isAfter(clock.get()));
            clock.set(start.plusMinutes(21));
            return Mono.empty();
        });
        when(storageStrategy.exists(bucket, "attempt/slow-second.webp")).thenReturn(Mono.just(false));

        assertEquals(2, attemptCleanupService.cleanupDueAttempts(clock::get));

        var failed = finalizeAttemptRepository.findById("slow-first").orElseThrow();
        var cleaned = finalizeAttemptRepository.findById("slow-second").orElseThrow();
        assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED, failed.getStatus());
        assertEquals(start.plusMinutes(35), failed.getNextCleanupAt());
        assertEquals(MediaFinalizeAttemptStatus.CLEANED, cleaned.getStatus());
        assertEquals(start.plusMinutes(21).plusDays(1), cleaned.getNextCleanupAt());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void expiredCleanupWorkerStopsBeforeFurtherStorageOperations(boolean reclaimed) {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        String bucket = "profile-bucket";
        String primary = "attempt/slow-primary.webp";
        String feed = "attempt/slow-feed.webp";
        var finalize = finalizeClaimService.claim(7L, asset.getId(), bucket).orElseThrow();
        assertTrue(finalizeClaimService.recordObjectKeys(finalize, primary, feed));
        finalizeClaimService.release(finalize);
        LocalDateTime start = LocalDateTime.now().plusSeconds(1).withNano(0).plusSeconds(1);
        var clock = new java.util.concurrent.atomic.AtomicReference<>(start);
        var replacement = new java.util.concurrent.atomic.AtomicReference<String>();
        when(storageStrategy.deleteChecked(bucket, primary)).thenAnswer(invocation -> {
            clock.set(start.plusMinutes(15));
            if (reclaimed) {
                replacement.set(finalizeClaimService.claimDueAttemptCleanup(finalize.token(), clock.get())
                        .orElseThrow().token());
            }
            return Mono.empty();
        });
        when(storageStrategy.exists(bucket, primary)).thenReturn(Mono.just(false));
        when(storageStrategy.deleteChecked(bucket, feed)).thenReturn(Mono.empty());
        when(storageStrategy.exists(bucket, feed)).thenReturn(Mono.just(false));

        assertEquals(1, attemptCleanupService.cleanupDueAttempts(clock::get));

        org.mockito.Mockito.verify(storageStrategy, org.mockito.Mockito.never()).exists(bucket, primary);
        org.mockito.Mockito.verify(storageStrategy, org.mockito.Mockito.never()).deleteChecked(bucket, feed);
        var attempt = finalizeAttemptRepository.findById(finalize.token()).orElseThrow();
        if (reclaimed) {
            assertEquals(MediaFinalizeAttemptStatus.CLEANUP_PROCESSING, attempt.getStatus());
            assertEquals(replacement.get(), attempt.getCleanupToken());
        } else {
            assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED, attempt.getStatus());
            assertEquals(start.plusMinutes(30), attempt.getNextCleanupAt());
        }
    }

    @Test
    void dueCleanupDoesNotStarveLaterAttemptsWhenFirstPageClaimsFail() {
        MediaAsset asset = mediaAssetRepository.saveAndFlush(pendingAsset());
        LocalDateTime now = LocalDateTime.now();
        for (int i = 0; i < 101; i++) {
            String id = i == 100 ? "next-page" : "blocked-%03d".formatted(i);
            jdbc.update("""
                    INSERT INTO media_finalize_attempts
                    (attempt_id, media_asset_id, media_domain, bucket_name, state,
                     next_cleanup_at, cleanup_attempt_count, created_at, updated_at)
                    VALUES (?, ?, 'PROFILE', 'profile-bucket', 'CLEANUP_REQUIRED', ?, 0, ?, ?)
                    """, id, asset.getId(), now.minusSeconds(1), now, now);
        }
        org.mockito.Mockito.doThrow(new org.springframework.dao.TransientDataAccessResourceException("synthetic claim error"))
                .when(finalizeAttemptRepository).claimDueCleanup(
                        org.mockito.ArgumentMatchers.startsWith("blocked-"), org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        assertEquals(101, attemptCleanupService.cleanupDueAttempts(now));

        assertEquals(MediaFinalizeAttemptStatus.CLEANED,
                finalizeAttemptRepository.findById("next-page").orElseThrow().getStatus());
        var blocked = finalizeAttemptRepository.findById("blocked-000").orElseThrow();
        assertEquals(MediaFinalizeAttemptStatus.CLEANUP_REQUIRED, blocked.getStatus());
        assertEquals(0, blocked.getCleanupAttemptCount());
    }

    private MediaAsset pendingAsset() {
        return MediaAsset.builder()
                .ownerUserId(7L)
                .domain(MediaDomain.PROFILE)
                .status(MediaAssetStatus.PENDING)
                .originalFileName("avatar.png")
                .declaredContentType("image/png")
                .declaredBytes(64L)
                .declaredWidth(16)
                .declaredHeight(16)
                .stagingObjectKey("media/staging/profile/7/avatar.png")
                .uploadExpiresAt(LocalDateTime.now().plusDays(1))
                .build();
    }
}
