package com.example.media.service;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.common.image.ImageOptimizationMetricsService;
import com.example.media.dto.MediaCleanupTargetReport;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaCleanupTarget;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;

/** 배치 정리와 스토리지 객체 삭제를 담당한다. 트랜잭션 경계는 {@link MediaUploadService}가 가진다. */
@RequiredArgsConstructor
@Slf4j
class MediaAssetCleanupService {

    private static final long STAGING_UPLOAD_QUIESCENCE_MINUTES = 15;
    private static final Pattern LEGACY_CHEER_STAGING_PLACEHOLDER = Pattern.compile(
            "staging/cheer-upload/[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    private final MediaAssetRepository mediaAssetRepository;
    private final MediaFinalizeClaimService finalizeClaimService;
    private final MediaFinalizeAttemptCleanupService finalizeAttemptCleanupService;
    private final MediaAssetLinkRepository mediaAssetLinkRepository;
    private final StorageStrategy storageStrategy;
    private final StorageConfig storageConfig;
    private final ImageOptimizationMetricsService metricsService;
    private final MediaCleanupReferenceGuard cleanupReferences;

    MediaCleanupTargetReport cleanupExpiredPendingAssets() {
        LocalDateTime cutoff = LocalDateTime.now().minusHours(storageConfig.getMediaPendingRetentionHours());
        List<MediaAsset> expiredAssets = mediaAssetRepository.findByStatusAndUploadExpiresAtBeforeOrderByUploadExpiresAtAscIdAsc(
                MediaAssetStatus.PENDING,
                cutoff,
                cleanupPageRequest());
        int deletedCount = 0;
        int errorCount = 0;
        for (MediaAsset asset : expiredAssets) {
            MediaFinalizeClaimService.FinalizeCleanupClaim cleanupClaim = finalizeClaimService
                    .claimExpiredPendingForCleanup(asset, LocalDateTime.now(), cutoff)
                    .orElse(null);
            if (cleanupClaim == null) {
                continue;
            }
            if (cleanupExpiredFinalizeObjects(cleanupClaim)) {
                metricsService.recordMediaCleanup("pending", "deleted");
                deletedCount++;
            } else {
                metricsService.recordMediaCleanup("pending", "error");
                log.warn("Expired pending media cleanup failed: assetId={}", asset.getId());
                errorCount++;
            }
        }

        List<MediaAsset> expiredFinalizingAssets = mediaAssetRepository
                        .findByStatusAndFinalizeLeaseUntilBeforeAndUploadExpiresAtBeforeOrderByFinalizeLeaseUntilAscUploadExpiresAtAscIdAsc(
                        MediaAssetStatus.FINALIZING,
                        LocalDateTime.now(),
                        cutoff,
                        cleanupPageRequest());
        for (MediaAsset asset : expiredFinalizingAssets) {
            MediaFinalizeClaimService.FinalizeCleanupClaim cleanupClaim = finalizeClaimService
                    .claimExpiredForCleanup(asset, LocalDateTime.now(), cutoff)
                    .orElse(null);
            if (cleanupClaim == null) {
                continue;
            }
            if (cleanupExpiredFinalizeObjects(cleanupClaim)) {
                metricsService.recordMediaCleanup("pending", "deleted");
                deletedCount++;
            } else {
                metricsService.recordMediaCleanup("pending", "error");
                log.warn("Expired media finalize cleanup failed: assetId={}", asset.getId());
                errorCount++;
            }
        }
        return new MediaCleanupTargetReport(
                MediaCleanupTarget.PENDING, expiredAssets.size() + expiredFinalizingAssets.size(), deletedCount, errorCount);
    }

    private boolean cleanupExpiredFinalizeObjects(MediaFinalizeClaimService.FinalizeCleanupClaim cleanupClaim) {
        MediaAsset asset = cleanupClaim.asset();
        String bucket = asset.getDomain().resolveBucket(storageConfig);
        boolean allDeleted = deleteAndConfirmAbsentStaging(bucket, asset);
        allDeleted &= deleteOutputAndConfirmAbsent(bucket, asset.getFinalizeObjectKey());
        allDeleted &= deleteOutputAndConfirmAbsent(bucket, asset.getFinalizeFeedObjectKey());
        allDeleted &= finalizeAttemptCleanupService.cleanupForAsset(asset.getId());
        return allDeleted && finalizeClaimService.markExpiredCleanupComplete(cleanupClaim);
    }

    void cleanupReadyStagingObjects(LocalDateTime now) {
        LocalDateTime eligibleBefore = now.minusMinutes(STAGING_UPLOAD_QUIESCENCE_MINUTES);
        long afterId = 0L;
        List<MediaAsset> batch;
        do {
            batch = mediaAssetRepository
                    .findByStatusAndStagingObjectKeyIsNotNullAndStagingObjectKeyNotAndUploadExpiresAtBeforeAndIdGreaterThanOrderByIdAsc(
                            MediaAssetStatus.READY,
                            MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                            eligibleBefore,
                            afterId,
                            cleanupPageRequest());
            for (MediaAsset asset : batch) {
                afterId = asset.getId();
                String stagingKey = asset.getStagingObjectKey();
                if (deleteAndConfirmAbsentStaging(asset.getDomain().resolveBucket(storageConfig), asset)) {
                    mediaAssetRepository.clearReadyStagingObjectKey(
                            asset.getId(),
                            stagingKey,
                            MediaAsset.CLEARED_STAGING_OBJECT_KEY,
                            now,
                            eligibleBefore);
                } else {
                    log.warn("Ready media staging cleanup will retry: assetId={}", asset.getId());
                }
            }
        } while (batch.size() == Math.max(1, storageConfig.getMediaCleanupBatchSize()));
    }

    int cleanupExpiredFinalizeAttempts() {
        return finalizeAttemptCleanupService.cleanupDueAttempts();
    }

    void cleanupDeletedFinalizeTombstones() {
        List<MediaAsset> tombstones = mediaAssetRepository
                .findByStatusAndFinalizeTokenIsNotNullAndFinalizeLeaseUntilBeforeOrderByFinalizeLeaseUntilAscIdAsc(
                        MediaAssetStatus.DELETED, LocalDateTime.now(), cleanupPageRequest());
        for (MediaAsset asset : tombstones) {
            MediaFinalizeClaimService.FinalizeCleanupClaim cleanupClaim = finalizeClaimService
                    .claimDeletedTombstoneForCleanup(asset, LocalDateTime.now())
                    .orElse(null);
            if (cleanupClaim == null) {
                continue;
            }
            boolean allAbsent = deleteTombstoneObjects(cleanupClaim.asset());
            if (allAbsent) {
                if (cleanupClaim.asset().getFinalizeCleanupVerifiedAt() == null) {
                    finalizeClaimService.updateDeletedTombstoneVerification(cleanupClaim, LocalDateTime.now());
                } else {
                    finalizeClaimService.clearDeletedTombstone(cleanupClaim);
                }
            } else {
                finalizeClaimService.updateDeletedTombstoneVerification(cleanupClaim, null);
            }
        }
    }

    MediaCleanupTargetReport cleanupUnlinkedReadyAssets() {
        LocalDateTime cutoff = LocalDateTime.now().minusHours(storageConfig.getMediaOrphanRetentionHours());
        PageRequest page = cleanupPageRequest();
        int scannedCount = 0;
        int deletedCount = 0;
        int errorCount = 0;
        List<MediaAsset> candidates = mediaAssetRepository.findUnlinkedAssetsOlderThan(MediaAssetStatus.READY, cutoff, page);
        while (!candidates.isEmpty()) {
            for (MediaAsset asset : candidates) {
                scannedCount++;
                try {
                    var claim = finalizeClaimService.claimUnlinkedMediaForCleanup(
                            asset.getId(), asset.getOwnerUserId(), asset.getDomain(), cutoff).orElse(null);
                    if (claim == null) continue;
                    if (cleanupTombstoneObjects(claim)) {
                        metricsService.recordMediaCleanup("orphan", "deleted");
                        deletedCount++;
                    } else {
                        metricsService.recordMediaCleanup("orphan", "error");
                        errorCount++;
                    }
                } catch (RuntimeException ex) {
                    metricsService.recordMediaCleanup("orphan", "error");
                    log.warn("Media orphan cleanup failed: assetId={}, cause={}", asset.getId(), ex.getMessage());
                    errorCount++;
                }
                if (deletedCount + errorCount == page.getPageSize()) {
                    return new MediaCleanupTargetReport(MediaCleanupTarget.ORPHAN, scannedCount, deletedCount, errorCount);
                }
            }
            if (candidates.size() < page.getPageSize()) {
                break;
            }
            MediaAsset last = candidates.getLast();
            // Skipped rows remain READY, so advance by their stable sort keys.
            candidates = mediaAssetRepository.findUnlinkedAssetsOlderThanAfter(
                    MediaAssetStatus.READY, cutoff, last.getCreatedAt(), last.getId(), page);
        }
        return new MediaCleanupTargetReport(MediaCleanupTarget.ORPHAN, scannedCount, deletedCount, errorCount);
    }

    private PageRequest cleanupPageRequest() {
        return PageRequest.of(0, Math.max(1, storageConfig.getMediaCleanupBatchSize()));
    }

    /** @return 삭제됐거나 지울 것이 없으면 true, 실패하면 false */
    boolean tryDelete(String bucket, String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return true;
        }
        try {
            storageStrategy.deleteChecked(bucket, objectKey).block();
            return true;
        } catch (Exception ex) {
            log.warn("Media object delete failed: key={}, cause={}", objectKey, ex.getMessage());
            return false;
        }
    }

    private boolean deleteAndConfirmAbsent(String bucket, String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return true;
        }
        if (!tryDelete(bucket, objectKey)) {
            return false;
        }
        try {
            return Boolean.FALSE.equals(storageStrategy.exists(bucket, objectKey).block());
        } catch (Exception ex) {
            log.warn("Media object absence check failed: key={}, cause={}", objectKey, ex.getMessage());
            return false;
        }
    }

    boolean deleteAndConfirmAbsentStaging(String bucket, MediaAsset asset) {
        String stagingKey = asset.getStagingObjectKey();
        // Direct cheer uploads historically wrote this placeholder to the DB but uploaded only the final object.
        if (asset.getDomain() == MediaDomain.CHEER && stagingKey != null
                && Integer.valueOf(0).equals(asset.getDeclaredWidth())
                && Integer.valueOf(0).equals(asset.getDeclaredHeight())
                && LEGACY_CHEER_STAGING_PLACEHOLDER.matcher(stagingKey).matches()) {
            return true;
        }
        if (!isSafeStagingKey(stagingKey)) {
            log.error("Media staging key requires manual review; storage object retained");
            return false;
        }
        return MediaAsset.CLEARED_STAGING_OBJECT_KEY.equals(stagingKey)
                || deleteAndConfirmAbsent(bucket, stagingKey);
    }

    private boolean isSafeStagingKey(String stagingKey) {
        return stagingKey == null || stagingKey.isBlank() || MediaAsset.CLEARED_STAGING_OBJECT_KEY.equals(stagingKey)
                || (stagingKey.startsWith("media/staging/") && stagingKey.length() > "media/staging/".length());
    }

    boolean cleanupTombstoneObjects(MediaFinalizeClaimService.FinalizeCleanupClaim claim) {
        boolean allAbsent = deleteTombstoneObjects(claim.asset());
        finalizeClaimService.updateDeletedTombstoneVerification(
                claim, allAbsent ? LocalDateTime.now() : null);
        return allAbsent;
    }

    private boolean deleteTombstoneObjects(MediaAsset asset) {
        String bucket = asset.getDomain().resolveBucket(storageConfig);
        try {
            if (mediaAssetLinkRepository.existsByAssetId(asset.getId())) {
                log.warn("Media tombstone cleanup deferred because the asset may still be referenced: assetId={}", asset.getId());
                return false;
            }
        } catch (RuntimeException exception) {
            log.warn("Media tombstone reference check will retry: assetId={}, cause={}",
                    asset.getId(), exception.getClass().getSimpleName());
            return false;
        }
        boolean allAbsent = true;
        allAbsent &= deleteOutputAndConfirmAbsent(bucket, asset.getObjectKey());
        allAbsent &= deleteOutputAndConfirmAbsent(bucket, asset.getFinalizeObjectKey());
        allAbsent &= deleteOutputAndConfirmAbsent(bucket, asset.getFinalizeFeedObjectKey());
        allAbsent &= finalizeAttemptCleanupService.cleanupForAsset(asset.getId());
        // A presigned PUT can still finish while output cleanup is running. Check staging last,
        // so that any late object is deleted before its tombstone can be cleared.
        allAbsent &= deleteAndConfirmAbsentStaging(bucket, asset);
        return allAbsent;
    }

    private boolean deleteOutputAndConfirmAbsent(String bucket, String key) {
        return canDeleteOutput(bucket, key) && deleteAndConfirmAbsent(bucket, key);
    }

    boolean canDeleteOutput(String bucket, String key) {
        try {
            return !cleanupReferences.hasReference(bucket, key);
        } catch (RuntimeException exception) {
            log.warn("Media output reference check will retry: cause={}", exception.getClass().getSimpleName());
            return false;
        }
    }
}
