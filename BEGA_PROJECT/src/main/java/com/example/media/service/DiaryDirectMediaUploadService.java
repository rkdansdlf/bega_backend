package com.example.media.service;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.common.image.ImageUtil;
import com.example.media.dto.InitMediaUploadRequest;
import com.example.media.entity.MediaDomain;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Makes each direct diary upload recoverable before writing its unique storage key. */
@Service
@RequiredArgsConstructor
@Slf4j
public class DiaryDirectMediaUploadService {
    private final MediaQuotaService quota;
    private final MediaRateLimitService rateLimit;
    private final MediaUploadValidationService validation;
    private final MediaFinalizeClaimService claims;
    private final MediaFinalizeAttemptCleanupService cleanup;
    private final StorageStrategy storage;
    private final StorageConfig config;
    private final ImageUtil imageUtil;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public String upload(Long ownerId, ImageUtil.ProcessedImage processed) {
        var dimension = imageUtil.getImageDimension(processed.getBytes());
        var request = new InitMediaUploadRequest(MediaDomain.DIARY, "diary." + processed.getExtension(),
                processed.getContentType(), (long) processed.getSize(), dimension.width(), dimension.height());
        rateLimit.assertUploadAllowed(ownerId, MediaDomain.DIARY);
        validation.validateInitRequest(request);
        var asset = quota.reserveUpload(ownerId, request);
        String bucket = config.getDiaryBucket();
        MediaFinalizeClaimService.FinalizeClaim claim;
        try {
            claim = claims.claim(ownerId, asset.getId(), bucket)
                    .orElseThrow(() -> new IllegalStateException("Diary media upload claim unavailable"));
        } catch (RuntimeException failure) {
            try { quota.cancelUnissuedReservation(ownerId, asset.getId()); }
            catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
        try {
            String key = MediaDomain.DIARY.buildFinalObjectKey(ownerId, asset.getId(), claim.token(), processed.getExtension());
            if (!claims.recordObjectKeys(claim, key, null) || !claims.renew(claim)) {
                throw new IllegalStateException("Diary media upload claim lost before storage write");
            }
            if (storage.uploadBytes(processed.getBytes(), processed.getContentType(), bucket, key).block() == null) {
                throw new IllegalStateException("Diary media upload returned no storage key");
            }
            if (!claims.renew(claim) || claims.complete(claim, new MediaFinalizeClaimService.FinalizedObject(
                    key, processed.getContentType(), processed.getSize(), dimension.width(), dimension.height()), null).isEmpty()) {
                throw new IllegalStateException("Diary media upload claim lost before publication");
            }
            return key;
        } catch (RuntimeException failure) {
            try { cleanup.cleanupAfterFailedFinalize(claim); }
            catch (RuntimeException cleanupFailure) {
                log.warn("Diary media attempt cleanup will retry: assetId={}, error={}", asset.getId(),
                        cleanupFailure.getClass().getSimpleName());
                failure.addSuppressed(cleanupFailure);
            }
            try { claims.release(claim); }
            catch (RuntimeException releaseFailure) { failure.addSuppressed(releaseFailure); }
            try { quota.cancelUnissuedReservation(ownerId, asset.getId()); }
            catch (RuntimeException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }
}
