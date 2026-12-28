package com.example.media.service;

import com.example.cheerboard.service.CheerPurgeCoordination;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.PresignedUpload;
import com.example.cheerboard.storage.strategy.StorageOperationException;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.cheerboard.storage.strategy.StoredObject;
import com.example.cheerboard.storage.strategy.StoredObjectMetadata;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.InternalServerBusinessException;
import com.example.common.exception.NotFoundBusinessException;
import com.example.common.exception.ServiceUnavailableBusinessException;
import com.example.common.image.ImageOptimizationMetricsService;
import com.example.common.image.ImageUtil;
import com.example.media.dto.MediaCleanupTargetReport;
import com.example.media.dto.FinalizeMediaUploadResponse;
import com.example.media.dto.InitMediaUploadRequest;
import com.example.media.dto.InitMediaUploadResponse;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.support.ByteArrayMultipartFile;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

@Service
@Slf4j
public class MediaUploadService {

    private final MediaAssetRepository mediaAssetRepository;
    private final MediaFinalizeClaimService finalizeClaimService;
    private final MediaFinalizeAttemptCleanupService finalizeAttemptCleanupService;
    private final MediaAssetLinkRepository mediaAssetLinkRepository;
    private final StorageStrategy storageStrategy;
    private final StorageConfig storageConfig;
    private final MediaUploadValidationService validationService;
    private final MediaQuotaService mediaQuotaService;
    private final MediaRateLimitService mediaRateLimitService;
    private final ImageUtil imageUtil;
    private final ImageOptimizationMetricsService metricsService;
    private final MediaAssetCleanupService assetCleanup;
    private final MediaAccountDeletionService accountDeletion;

    public MediaUploadService(
            MediaAssetRepository mediaAssetRepository,
            MediaFinalizeClaimService finalizeClaimService,
            MediaFinalizeAttemptCleanupService finalizeAttemptCleanupService,
            MediaAssetLinkRepository mediaAssetLinkRepository,
            StorageStrategy storageStrategy,
            StorageConfig storageConfig,
            MediaUploadValidationService validationService,
            MediaQuotaService mediaQuotaService,
            MediaRateLimitService mediaRateLimitService,
            ImageUtil imageUtil,
            ImageOptimizationMetricsService metricsService,
            MediaCleanupReferenceGuard cleanupReferences) {
        this.mediaAssetRepository = mediaAssetRepository;
        this.finalizeClaimService = finalizeClaimService;
        this.finalizeAttemptCleanupService = finalizeAttemptCleanupService;
        this.mediaAssetLinkRepository = mediaAssetLinkRepository;
        this.storageStrategy = storageStrategy;
        this.storageConfig = storageConfig;
        this.validationService = validationService;
        this.mediaQuotaService = mediaQuotaService;
        this.mediaRateLimitService = mediaRateLimitService;
        this.imageUtil = imageUtil;
        this.metricsService = metricsService;
        this.assetCleanup = new MediaAssetCleanupService(
                mediaAssetRepository, finalizeClaimService, finalizeAttemptCleanupService, mediaAssetLinkRepository,
                storageStrategy, storageConfig, metricsService, cleanupReferences);
        this.accountDeletion = new MediaAccountDeletionService(
                mediaAssetRepository, finalizeClaimService, mediaAssetLinkRepository);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public InitMediaUploadResponse initUpload(Long userId, InitMediaUploadRequest request) {
        mediaRateLimitService.assertUploadAllowed(userId, request.domain());
        validationService.validateInitRequest(request);
        MediaAsset asset = mediaQuotaService.reserveUpload(userId, request);
        try {
            metricsService.recordMediaInit(request.domain().name());
            String stagingObjectKey = asset.getStagingObjectKey();
            PresignedUpload presignedUpload = storageStrategy
                    .presignPut(
                            request.domain().resolveBucket(storageConfig),
                            stagingObjectKey,
                            request.contentType(),
                            request.contentLength(),
                            storageConfig.getMediaUploadUrlTtlSeconds())
                    .block();
            if (presignedUpload == null || presignedUpload.url() == null || presignedUpload.url().isBlank()) {
                throw new InternalServerBusinessException("MEDIA_UPLOAD_INIT_FAILED", "업로드 URL 생성에 실패했습니다.");
            }

            return new InitMediaUploadResponse(
                    asset.getId(),
                    presignedUpload.url(),
                    stagingObjectKey,
                    asset.getUploadExpiresAt().toInstant(ZoneOffset.UTC),
                    presignedUpload.requiredHeaders());
        } catch (RuntimeException failure) {
            try {
                mediaQuotaService.cancelUnissuedReservation(userId, asset.getId());
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
                log.warn("Unissued media reservation cleanup will retry: assetId={}, error={}",
                        asset.getId(), cleanupFailure.getClass().getSimpleName());
            }
            throw failure;
        }
    }

    /**
     * OCI I/O는 짧은 claim/commit 트랜잭션 사이에서 실행해 DB 커넥션을 점유하지 않습니다.
     */
    public FinalizeMediaUploadResponse finalizeUpload(Long userId, Long assetId) {
        MediaAsset existingAsset = mediaAssetRepository.findByIdAndOwnerUserId(assetId, userId)
                .orElseThrow(() -> new NotFoundBusinessException("MEDIA_ASSET_NOT_FOUND", "업로드 대상을 찾을 수 없습니다."));

        if (existingAsset.getStatus() == MediaAssetStatus.READY && existingAsset.getObjectKey() != null) {
            return buildFinalizeResponse(existingAsset);
        }
        if (existingAsset.getStatus() != MediaAssetStatus.PENDING
                && existingAsset.getStatus() != MediaAssetStatus.FINALIZING) {
            throw new BadRequestBusinessException("MEDIA_ASSET_INVALID_STATUS", "완료할 수 없는 업로드 상태입니다.");
        }

        String bucket = existingAsset.getDomain().resolveBucket(storageConfig);
        MediaFinalizeClaimService.FinalizeClaim claim = finalizeClaimService
                .claim(userId, assetId, bucket)
                .orElse(null);
        if (claim == null) {
            MediaAsset latestAsset = mediaAssetRepository.findByIdAndOwnerUserId(assetId, userId)
                    .orElseThrow(() -> new NotFoundBusinessException(
                            "MEDIA_ASSET_NOT_FOUND", "업로드 대상을 찾을 수 없습니다."));
            if (latestAsset.getStatus() == MediaAssetStatus.READY && latestAsset.getObjectKey() != null) {
                return buildFinalizeResponse(latestAsset);
            }
            if (latestAsset.getStatus() == MediaAssetStatus.PENDING
                    || latestAsset.getStatus() == MediaAssetStatus.FINALIZING) {
                throw new ServiceUnavailableBusinessException(
                        "MEDIA_FINALIZATION_IN_PROGRESS", "이미지 처리가 진행 중입니다. 잠시 후 다시 시도해 주세요.");
            }
            throw new BadRequestBusinessException("MEDIA_ASSET_INVALID_STATUS", "완료할 수 없는 업로드 상태입니다.");
        }

        MediaAsset asset = claim.asset();
        String finalObjectKey = null;
        String feedObjectKey = null;
        try {
            boolean previousObjectsDeleted = assetCleanup.canDeleteOutput(bucket, asset.getFinalizeObjectKey())
                    && assetCleanup.tryDelete(bucket, asset.getFinalizeObjectKey());
            previousObjectsDeleted &= assetCleanup.canDeleteOutput(bucket, asset.getFinalizeFeedObjectKey())
                    && assetCleanup.tryDelete(bucket, asset.getFinalizeFeedObjectKey());
            if (!previousObjectsDeleted) {
                throw new ServiceUnavailableBusinessException(
                        "MEDIA_STORAGE_TEMPORARILY_UNAVAILABLE", "이전 이미지 처리 정리 중입니다. 잠시 후 다시 시도해 주세요.");
            }
            if ((asset.getFinalizeObjectKey() != null || asset.getFinalizeFeedObjectKey() != null)
                    && !finalizeClaimService.clearObjectKeys(claim)) {
                throw finalizeClaimLost();
            }
            if (!finalizeClaimService.renew(claim)) {
                throw finalizeClaimLost();
            }

            Boolean exists = storageStrategy.exists(bucket, asset.getStagingObjectKey()).block();
            if (exists == null || !exists) {
                throw new NotFoundBusinessException("MEDIA_STAGING_OBJECT_NOT_FOUND", "업로드한 파일을 찾을 수 없습니다.");
            }

            StoredObjectMetadata metadata = storageStrategy.head(bucket, asset.getStagingObjectKey()).block();
            validationService.validateStoredObjectMetadata(asset, metadata);

            StoredObject storedObject = storageStrategy.download(bucket, asset.getStagingObjectKey()).block();
            if (storedObject == null || storedObject.bytes() == null || storedObject.bytes().length == 0) {
                throw new BadRequestBusinessException("MEDIA_STAGING_OBJECT_EMPTY", "업로드한 파일이 비어 있습니다.");
            }

            String actualContentType = storedObject.contentType();
            ByteArrayMultipartFile uploadedFile = new ByteArrayMultipartFile(
                    asset.getOriginalFileName(),
                    actualContentType != null && !actualContentType.isBlank() ? actualContentType : asset.getDeclaredContentType(),
                    storedObject.bytes());

            ImageUtil.ImageDimension actualDimension = validationService.getActualDimension(storedObject.bytes());
            validationService.validateDeclaredMatchesActual(asset, actualDimension, storedObject.size(), uploadedFile.getContentType());
            validationService.validateFinalizedUpload(asset.getDomain(), uploadedFile);

            String metricSource = "media_" + asset.getDomain().getPathSegment();
            ImageUtil.ProcessedImage processedImage = switch (asset.getDomain()) {
                case PROFILE -> imageUtil.processProfileImage(uploadedFile, metricSource);
                case DIARY, SEAT_VIEW, CHEER, CHAT -> imageUtil.process(uploadedFile, metricSource);
            };
            ImageUtil.ImageDimension storedDimension = validationService.getActualDimension(processedImage.getBytes());
            finalObjectKey = asset.getDomain().buildFinalObjectKey(
                    userId, asset.getId(), claim.token(), processedImage.getExtension());

            ImageUtil.ProcessedImage feedImage = null;
            ImageUtil.ImageDimension feedDimension = null;
            if (asset.getDomain() == MediaDomain.PROFILE) {
                feedImage = imageUtil.processFeedProfileImage(uploadedFile, "media_profile_feed");
                feedDimension = validationService.getActualDimension(feedImage.getBytes());
                feedObjectKey = asset.getDomain().buildProfileFeedObjectKey(
                        userId, asset.getId(), claim.token(), feedImage.getExtension());
            }

            if (!finalizeClaimService.recordObjectKeys(claim, finalObjectKey, feedObjectKey)
                    || !finalizeClaimService.renew(claim)) {
                throw finalizeClaimLost();
            }
            storageStrategy.uploadBytes(
                    processedImage.getBytes(),
                    processedImage.getContentType(),
                    bucket,
                    finalObjectKey).block();
            if (feedImage != null) {
                storageStrategy.uploadBytes(feedImage.getBytes(), feedImage.getContentType(), bucket, feedObjectKey).block();
            }

            if (!finalizeClaimService.renew(claim)) {
                throw finalizeClaimLost();
            }

            MediaFinalizeClaimService.FinalizedObject primary = new MediaFinalizeClaimService.FinalizedObject(
                    finalObjectKey,
                    processedImage.getContentType(),
                    processedImage.getSize(),
                    storedDimension.width(),
                    storedDimension.height());
            MediaFinalizeClaimService.FinalizedObject feed = feedImage == null
                    ? null
                    : new MediaFinalizeClaimService.FinalizedObject(
                            feedObjectKey,
                            feedImage.getContentType(),
                            feedImage.getSize(),
                            feedDimension.width(),
                            feedDimension.height());
            asset = finalizeClaimService.complete(claim, primary, feed).orElseThrow(this::finalizeClaimLost);
        } catch (StorageOperationException ex) {
            cleanupFinalizeAttempt(claim);
            finalizeClaimService.release(claim);
            if (ex.isObjectNotFound()) {
                metricsService.recordMediaFinalize(asset.getDomain().name(), "failure");
                throw new NotFoundBusinessException("MEDIA_STAGING_OBJECT_NOT_FOUND", "업로드한 파일을 찾을 수 없습니다.");
            }
            metricsService.recordMediaFinalize(asset.getDomain().name(), "storage_unavailable");
            log.warn("Media finalize storage failure, keeping PENDING: assetId={}, kind={}, cause={}",
                    asset.getId(), ex.getKind(), ex.getMessage());
            if (ex.getKind() == StorageOperationException.Kind.TRANSIENT) {
                throw new ServiceUnavailableBusinessException(
                        "MEDIA_STORAGE_TEMPORARILY_UNAVAILABLE", "이미지 저장소가 일시적으로 응답하지 않습니다. 잠시 후 다시 시도해 주세요.");
            }
            throw new InternalServerBusinessException("MEDIA_STORAGE_FAILURE", "이미지 저장소 처리에 실패했습니다.");
        } catch (RuntimeException ex) {
            cleanupFinalizeAttempt(claim);
            finalizeClaimService.release(claim);
            metricsService.recordMediaFinalize(asset.getDomain().name(), "failure");
            throw ex;
        } catch (Exception ex) {
            cleanupFinalizeAttempt(claim);
            finalizeClaimService.release(claim);
            metricsService.recordMediaFinalize(asset.getDomain().name(), "failure");
            throw new InternalServerBusinessException("MEDIA_UPLOAD_FINALIZE_FAILED", "이미지 업로드 완료 처리에 실패했습니다.");
        }

        // DB가 READY로 커밋된 뒤에만 공유 staging 객체를 지운다. 실패하면 별도 cleanup이 재시도한다.
        // The presigned PUT may still be in flight or replayed until its expiry. Keep the
        // staging key for the scheduled cleanup even if this eager delete currently succeeds.
        assetCleanup.deleteAndConfirmAbsentStaging(bucket, asset);
        metricsService.recordMediaFinalize(asset.getDomain().name(), "success");
        return buildFinalizeResponse(asset);
    }

    @Transactional
    public void unlinkEntityMedia(MediaDomain domain, Long entityId) {
        accountDeletion.unlinkEntityMedia(domain, entityId);
    }

    public boolean hasPendingCheerPurge(Long userId) {
        return mediaAssetRepository.existsOwnerPurgePendingNotStale(userId,
                LocalDateTime.now(ZoneOffset.UTC).minus(CheerPurgeCoordination.CHEER_PURGE_HOLD_LIMIT));
    }

    /**
     * Reserves owned objects for deletion after the surrounding account transaction commits.
     * Returns how many owned assets could not be claimed for a reason other than a cheer purge,
     * so the caller can keep the account's cleanup retry pending instead of reporting completion.
     */
    @Transactional
    public int deleteOwnedAssetsForAccount(Long userId, Set<Long> protectedCheerPostIds) {
        return accountDeletion.deleteOwnedAssetsForAccount(userId, protectedCheerPostIds);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deleteUpload(Long userId, Long assetId) {
        MediaAsset asset = mediaAssetRepository.findByIdAndOwnerUserId(assetId, userId)
                .orElseThrow(() -> new NotFoundBusinessException("MEDIA_ASSET_NOT_FOUND", "업로드 대상을 찾을 수 없습니다."));
        if (mediaAssetLinkRepository.existsByAssetId(assetId)) {
            throw new BadRequestBusinessException("MEDIA_ASSET_LINKED", "이미 사용 중인 이미지는 삭제할 수 없습니다.");
        }

        MediaFinalizeClaimService.FinalizeCleanupClaim cleanupClaim = finalizeClaimService
                .claimOwnedAssetForDeletion(asset, userId)
                .orElseThrow(() -> new ServiceUnavailableBusinessException(
                        "MEDIA_DELETION_IN_PROGRESS", "이미지 삭제 처리가 진행 중입니다. 잠시 후 다시 시도해 주세요."));
        MediaAsset derivedAsset = mediaAssetRepository.findByDerivedFrom_Id(assetId).orElse(null);
        MediaFinalizeClaimService.FinalizeCleanupClaim derivedCleanupClaim = derivedAsset == null
                ? null
                : finalizeClaimService.claimOwnedAssetForDeletion(derivedAsset, userId).orElse(null);

        mediaAssetLinkRepository.deleteByAssetId(assetId);
        boolean allAbsent = assetCleanup.cleanupTombstoneObjects(cleanupClaim);
        if (derivedCleanupClaim != null) {
            mediaAssetLinkRepository.deleteByAssetId(derivedAsset.getId());
            allAbsent &= assetCleanup.cleanupTombstoneObjects(derivedCleanupClaim);
        }
        if (!allAbsent) {
            log.warn("Media upload delete left a retryable tombstone: assetId={}", assetId);
            throw new ServiceUnavailableBusinessException(
                    "MEDIA_STORAGE_TEMPORARILY_UNAVAILABLE", "이미지 삭제에 실패했습니다. 잠시 후 다시 시도해 주세요.");
        }
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public MediaCleanupTargetReport cleanupExpiredPendingAssets() {
        return assetCleanup.cleanupExpiredPendingAssets();
    }

    public void cleanupReadyStagingObjects() {
        cleanupReadyStagingObjects(LocalDateTime.now());
    }

    void cleanupReadyStagingObjects(LocalDateTime now) {
        assetCleanup.cleanupReadyStagingObjects(now);
    }

    public int cleanupExpiredFinalizeAttempts() {
        return assetCleanup.cleanupExpiredFinalizeAttempts();
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void cleanupDeletedFinalizeTombstones() {
        assetCleanup.cleanupDeletedFinalizeTombstones();
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public MediaCleanupTargetReport cleanupUnlinkedReadyAssets() {
        return assetCleanup.cleanupUnlinkedReadyAssets();
    }

    private FinalizeMediaUploadResponse buildFinalizeResponse(MediaAsset asset) {
        if (asset.getDomain() == MediaDomain.SEAT_VIEW) {
            return new FinalizeMediaUploadResponse(asset.getId(), asset.getObjectKey(), null);
        }
        String bucket = asset.getDomain().resolveBucket(storageConfig);
        String publicUrl = storageStrategy.getUrl(bucket, asset.getObjectKey(), storageConfig.getSignedUrlTtlSeconds()).block();
        if (publicUrl == null || publicUrl.isBlank()) {
            throw new InternalServerBusinessException("MEDIA_PUBLIC_URL_FAILED", "이미지 URL 생성에 실패했습니다.");
        }
        return new FinalizeMediaUploadResponse(asset.getId(), asset.getObjectKey(), publicUrl);
    }

    private void cleanupFinalizeAttempt(
            MediaFinalizeClaimService.FinalizeClaim claim) {
        finalizeAttemptCleanupService.cleanupAfterFailedFinalize(claim);
    }

    private ServiceUnavailableBusinessException finalizeClaimLost() {
        return new ServiceUnavailableBusinessException(
                "MEDIA_FINALIZATION_CLAIM_LOST", "이미지 처리 권한이 만료되었습니다. 다시 시도해 주세요.");
    }
}
