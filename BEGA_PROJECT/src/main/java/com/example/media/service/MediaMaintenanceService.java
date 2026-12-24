package com.example.media.service;

import com.example.common.validation.OwnerIdentity;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.service.ImageService;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.cheerboard.storage.strategy.StoredObject;
import com.example.common.image.ImageUtil;
import com.example.media.dto.MediaBackfillDomainReport;
import com.example.media.dto.MediaBackfillReport;
import com.example.media.dto.MediaCleanupReport;
import com.example.media.dto.MediaCleanupTargetReport;
import com.example.media.dto.MediaSmokeDomainReport;
import com.example.media.dto.MediaSmokeReport;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaCleanupTarget;
import com.example.media.entity.MediaDomain;
import com.example.media.support.ByteArrayMultipartFile;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.service.port.ChatMediaReferenceMaintenance;
import com.example.media.service.port.ChatMediaReferenceQuery;
import com.example.profile.storage.service.ProfileImageService;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import static com.example.media.service.MediaBackfillAuditSupport.isLegacyInternalPath;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@Slf4j
public class MediaMaintenanceService {

    private static final int MAX_SAMPLE_LIMIT = 50;
    private static final int MAX_BATCH_SIZE = 1000;

    private final MediaAssetRepository mediaAssetRepository;
    private final StorageStrategy storageStrategy;
    private final StorageConfig storageConfig;
    private final MediaObjectKeyGuard mediaObjectKeyGuard;
    private final MediaUploadService mediaUploadService;
    private final MediaFinalizeClaimService finalizeClaimService;
    private final MediaFinalizeAttemptCleanupService finalizeAttemptCleanupService;
    private final ImageUtil imageUtil;
    private final MediaSmokeService mediaSmokeService;
    private final MediaDomainBackfillService mediaDomainBackfillService;

    public MediaMaintenanceService(
            MediaAssetRepository mediaAssetRepository,
            UserRepository userRepository,
            BegaDiaryRepository begaDiaryRepository,
            ChatMediaReferenceQuery chatMediaReferenceQuery,
            StorageStrategy storageStrategy,
            StorageConfig storageConfig,
            ProfileImageService profileImageService,
            ImageService imageService,
            ChatMediaReferenceMaintenance chatMediaReferenceMaintenance,
            MediaLinkService mediaLinkService,
            MediaObjectKeyGuard mediaObjectKeyGuard,
            MediaUploadService mediaUploadService,
            MediaFinalizeClaimService finalizeClaimService,
            MediaFinalizeAttemptCleanupService finalizeAttemptCleanupService,
            MediaBackfillReferenceCommitService backfillReferenceCommitService,
            ImageUtil imageUtil) {
        this(
                mediaAssetRepository,
                userRepository,
                begaDiaryRepository,
                chatMediaReferenceQuery,
                storageStrategy,
                storageConfig,
                profileImageService,
                imageService,
                chatMediaReferenceMaintenance,
                mediaLinkService,
                mediaObjectKeyGuard,
                mediaUploadService,
                finalizeClaimService,
                finalizeAttemptCleanupService,
                backfillReferenceCommitService,
                imageUtil,
                null,
                null,
                null);
    }

    @Autowired
    public MediaMaintenanceService(
            MediaAssetRepository mediaAssetRepository,
            UserRepository userRepository,
            BegaDiaryRepository begaDiaryRepository,
            ChatMediaReferenceQuery chatMediaReferenceQuery,
            StorageStrategy storageStrategy,
            StorageConfig storageConfig,
            ProfileImageService profileImageService,
            ImageService imageService,
            ChatMediaReferenceMaintenance chatMediaReferenceMaintenance,
            MediaLinkService mediaLinkService,
            MediaObjectKeyGuard mediaObjectKeyGuard,
            MediaUploadService mediaUploadService,
            MediaFinalizeClaimService finalizeClaimService,
            MediaFinalizeAttemptCleanupService finalizeAttemptCleanupService,
            MediaBackfillReferenceCommitService backfillReferenceCommitService,
            ImageUtil imageUtil,
            MediaSmokeService mediaSmokeService,
            MediaBackfillAuditSupport mediaBackfillAuditSupport,
            MediaDomainBackfillService mediaDomainBackfillService) {
        this.mediaAssetRepository = mediaAssetRepository;
        this.storageStrategy = storageStrategy;
        this.storageConfig = storageConfig;
        this.mediaObjectKeyGuard = mediaObjectKeyGuard;
        this.mediaUploadService = mediaUploadService;
        this.finalizeClaimService = finalizeClaimService;
        this.finalizeAttemptCleanupService = finalizeAttemptCleanupService;
        this.imageUtil = imageUtil;
        this.mediaSmokeService = mediaSmokeService != null
                ? mediaSmokeService
                : new MediaSmokeService(mediaAssetRepository, storageStrategy, storageConfig);
        MediaBackfillAuditSupport resolvedAuditSupport = mediaBackfillAuditSupport != null
                ? mediaBackfillAuditSupport
                : new MediaBackfillAuditSupport(storageStrategy, storageConfig, mediaObjectKeyGuard);
        this.mediaDomainBackfillService = mediaDomainBackfillService != null
                ? mediaDomainBackfillService
                : new MediaDomainBackfillService(
                        mediaAssetRepository,
                        userRepository,
                        chatMediaReferenceQuery,
                        profileImageService,
                        imageService,
                        chatMediaReferenceMaintenance,
                        mediaLinkService,
                        backfillReferenceCommitService,
                        resolvedAuditSupport);
    }

    public MediaSmokeReport runSmoke(int sampleLimit, Collection<MediaDomain> requestedDomains) {
        int normalizedSampleLimit = clamp(sampleLimit, 1, MAX_SAMPLE_LIMIT);
        List<MediaDomain> domainsToRun = resolveDomains(requestedDomains);
        List<MediaSmokeDomainReport> domains = domainsToRun.stream()
                .map(domain -> mediaSmokeService.smokeDomain(domain, normalizedSampleLimit))
                .toList();
        boolean hasFailures = domains.stream().anyMatch(mediaSmokeService::hasSmokeFailures);
        return new MediaSmokeReport(
                normalizedSampleLimit,
                domainsToRun.stream().map(Enum::name).toList(),
                domains,
                hasFailures);
    }

    public MediaBackfillReport backfillExistingData(
            boolean apply,
            int batchSize,
            Collection<MediaDomain> requestedDomains,
            boolean clearBrokenChatImages) {
        if (apply && org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Media backfill must run outside an existing transaction");
        }
        int normalizedBatchSize = clamp(batchSize, 1, MAX_BATCH_SIZE);
        List<MediaDomain> domainsToRun = resolveDomains(requestedDomains);
        List<MediaBackfillDomainReport> domains = domainsToRun.stream()
                .map(domain -> switch (domain) {
                    case PROFILE -> mediaDomainBackfillService.backfillProfiles(apply, normalizedBatchSize, legacyPromotionSupport());
                    case DIARY -> mediaDomainBackfillService.backfillDiaries(apply, normalizedBatchSize, legacyPromotionSupport());
                    case SEAT_VIEW -> new MediaBackfillDomainReport(
                            "SEAT_VIEW", 0, 0, 0, 0, 0, 0, 0, List.of(), List.of(), List.of());
                    case CHAT -> mediaDomainBackfillService.backfillChats(apply, normalizedBatchSize, clearBrokenChatImages, legacyPromotionSupport());
                    case CHEER -> new MediaBackfillDomainReport(
                            "CHEER",
                            0,
                            0,
                            0,
                            0,
                            0,
                            0,
                            0,
                            List.of(),
                            List.of(),
                            List.of());
                })
                .toList();
        boolean hasFailures = domains.stream().anyMatch(report -> report.manualReviewCount() > 0);
        return new MediaBackfillReport(
                apply,
                normalizedBatchSize,
                domainsToRun.stream().map(Enum::name).toList(),
                domains,
                hasFailures);
    }

    public MediaCleanupReport runCleanup(Collection<MediaCleanupTarget> requestedTargets) {
        List<MediaCleanupTarget> targetsToRun = resolveCleanupTargets(requestedTargets);
        List<MediaCleanupTargetReport> targets = targetsToRun.stream()
                .map(target -> switch (target) {
                    case PENDING -> mediaUploadService.cleanupExpiredPendingAssets();
                    case ORPHAN -> mediaUploadService.cleanupUnlinkedReadyAssets();
                })
                .toList();
        boolean hasFailures = targets.stream().anyMatch(report -> report.errorCount() > 0);
        return new MediaCleanupReport(
                targetsToRun.stream().map(Enum::name).toList(),
                targets,
                hasFailures);
    }

    private MediaDomainBackfillService.LegacyPromotionSupport legacyPromotionSupport() {
        return new MediaDomainBackfillService.LegacyPromotionSupport() {
            @Override
            public ProfilePromotionResult promoteProfilePaths(
                    Long userId,
                    String profilePath,
                    String feedPath,
                    boolean allowLegacyMigration) {
                return MediaMaintenanceService.this.promoteProfilePaths(
                        userId, profilePath, feedPath, allowLegacyMigration);
            }

            @Override
            public String promoteManagedStoragePath(Long userId, MediaDomain domain, String storagePath) {
                return MediaMaintenanceService.this.promoteManagedStoragePath(userId, domain, storagePath);
            }
        };
    }

    private ProfilePromotionResult promoteProfilePaths(Long userId, String profilePath, String feedPath, boolean apply) {
        if (!StringUtils.hasText(profilePath) || !apply) {
            return new ProfilePromotionResult(profilePath, feedPath);
        }

        String normalizedProfile = profilePath.strip();
        if (MediaDomain.PROFILE.isManagedPath(normalizedProfile)) {
            MediaAsset primaryAsset = ensureManagedAsset(userId, MediaDomain.PROFILE, normalizedProfile);
            return new ProfilePromotionResult(primaryAsset.getObjectKey(), ensureProfileFeedAsset(primaryAsset));
        }

        if (isLegacyInternalPath(MediaDomain.PROFILE, normalizedProfile)) {
            return migrateLegacyProfileAsset(userId, normalizedProfile);
        }

        return new ProfilePromotionResult(normalizedProfile, feedPath);
    }

    private String promoteManagedStoragePath(Long userId, MediaDomain domain, String storagePath) {
        if (!StringUtils.hasText(storagePath)) {
            return storagePath;
        }

        String normalizedPath = storagePath.strip();
        if (domain.isManagedPath(normalizedPath)) {
            return ensureManagedAsset(userId, domain, normalizedPath).getObjectKey();
        }

        if (isLegacyInternalPath(domain, normalizedPath)) {
            return migrateLegacyStoragePath(userId, domain, normalizedPath);
        }

        return normalizedPath;
    }

    private MediaAsset ensureManagedAsset(Long userId, MediaDomain domain, String storagePath) {
        Optional<MediaAsset> existing = mediaAssetRepository.findByObjectKey(storagePath);
        if (existing.isPresent()) {
            MediaAsset asset = existing.get();
            validateManagedAsset(asset, userId, domain);
            return asset;
        }

        return registerExistingManagedAsset(userId, domain, storagePath);
    }

    private MediaAsset registerExistingManagedAsset(Long userId, MediaDomain domain, String storagePath) {
        StoredObject storedObject = downloadStoredObject(domain, storagePath);
        ImageUtil.ImageDimension dimension = imageUtil.getImageDimension(storedObject.bytes());
        String contentType = resolveContentType(storedObject, storagePath);
        MediaAsset asset = createBackfillAsset(
                userId,
                domain,
                extractFileName(storagePath),
                contentType,
                storedObject.size(),
                dimension,
                null);
        asset.markReady(storagePath, contentType, storedObject.size(), dimension.width(), dimension.height());
        return mediaAssetRepository.save(asset);
    }

    private ProfilePromotionResult migrateLegacyProfileAsset(Long userId, String storagePath) {
        StoredObject storedObject = downloadStoredObject(MediaDomain.PROFILE, storagePath);
        ImageUtil.ImageDimension sourceDimension = imageUtil.getImageDimension(storedObject.bytes());
        String originalFileName = extractFileName(storagePath);
        String sourceContentType = resolveContentType(storedObject, originalFileName);
        ByteArrayMultipartFile file = new ByteArrayMultipartFile(originalFileName, sourceContentType, storedObject.bytes());

        MediaAsset primaryAsset = createBackfillAsset(
                userId,
                MediaDomain.PROFILE,
                originalFileName,
                sourceContentType,
                storedObject.size(),
                sourceDimension,
                null);
        String bucket = storageConfig.getProfileBucket();
        var claim = claimBackfill(primaryAsset, bucket);
        try {
            ImageUtil.ProcessedImage processedImage = imageUtil.processProfileImage(file, "media_backfill_profile");
            ImageUtil.ImageDimension storedDimension = imageUtil.getImageDimension(processedImage.getBytes());
            ImageUtil.ProcessedImage feedImage = imageUtil.processFeedProfileImage(file, "media_backfill_profile_feed");
            ImageUtil.ImageDimension feedDimension = imageUtil.getImageDimension(feedImage.getBytes());
            String primaryKey = MediaDomain.PROFILE.buildFinalObjectKey(userId, primaryAsset.getId(), claim.token(), processedImage.getExtension());
            String feedKey = MediaDomain.PROFILE.buildProfileFeedObjectKey(userId, primaryAsset.getId(), claim.token(), feedImage.getExtension());
            recordBackfillKeys(claim, primaryKey, feedKey);
            storageStrategy.uploadBytes(processedImage.getBytes(), processedImage.getContentType(), bucket, primaryKey).block();
            if (!finalizeClaimService.renew(claim)) {
                throw new IllegalStateException("Media backfill claim was lost before feed upload");
            }
            storageStrategy.uploadBytes(feedImage.getBytes(), feedImage.getContentType(), bucket, feedKey).block();
            completeBackfill(claim, new MediaFinalizeClaimService.FinalizedObject(primaryKey, processedImage.getContentType(),
                    processedImage.getSize(), storedDimension.width(), storedDimension.height()),
                    new MediaFinalizeClaimService.FinalizedObject(feedKey, feedImage.getContentType(), feedImage.getSize(),
                            feedDimension.width(), feedDimension.height()));
            return new ProfilePromotionResult(primaryKey, feedKey);
        } catch (RuntimeException ex) {
            failBackfill(claim);
            throw ex;
        } catch (IOException ex) {
            failBackfill(claim);
            throw new IllegalStateException("기존 프로필 이미지 승격 중 오류가 발생했습니다.", ex);
        }
    }

    private String migrateLegacyStoragePath(Long userId, MediaDomain domain, String storagePath) {
        StoredObject storedObject = downloadStoredObject(domain, storagePath);
        ImageUtil.ImageDimension sourceDimension = imageUtil.getImageDimension(storedObject.bytes());
        String originalFileName = extractFileName(storagePath);
        String sourceContentType = resolveContentType(storedObject, originalFileName);
        ByteArrayMultipartFile file = new ByteArrayMultipartFile(originalFileName, sourceContentType, storedObject.bytes());

        MediaAsset asset = createBackfillAsset(
                userId,
                domain,
                originalFileName,
                sourceContentType,
                storedObject.size(),
                sourceDimension,
                null);
        String bucket = domain.resolveBucket(storageConfig);
        var claim = claimBackfill(asset, bucket);
        try {
            ImageUtil.ProcessedImage processedImage = imageUtil.process(file, "media_backfill_" + domain.getPathSegment());
            ImageUtil.ImageDimension storedDimension = imageUtil.getImageDimension(processedImage.getBytes());
            String finalObjectKey = domain.buildFinalObjectKey(userId, asset.getId(), claim.token(), processedImage.getExtension());
            recordBackfillKeys(claim, finalObjectKey, null);
            storageStrategy.uploadBytes(
                    processedImage.getBytes(),
                    processedImage.getContentType(),
                    bucket,
                    finalObjectKey).block();
            completeBackfill(claim, new MediaFinalizeClaimService.FinalizedObject(finalObjectKey,
                    processedImage.getContentType(), processedImage.getSize(), storedDimension.width(), storedDimension.height()), null);
            return finalObjectKey;
        } catch (RuntimeException ex) {
            failBackfill(claim);
            throw ex;
        } catch (IOException ex) {
            failBackfill(claim);
            throw new IllegalStateException("기존 이미지 승격 중 오류가 발생했습니다.", ex);
        }
    }

    private String ensureProfileFeedAsset(MediaAsset primaryAsset) {
        Optional<MediaAsset> existingFeedAsset = mediaAssetRepository.findByDerivedFrom_Id(primaryAsset.getId());
        if (existingFeedAsset.filter(asset -> asset.getStatus() == MediaAssetStatus.DELETED).isPresent()) {
            mediaAssetRepository.detachClearedProfileDerivative(
                    existingFeedAsset.get().getId(), primaryAsset.getId(),
                    MediaAsset.CLEARED_STAGING_OBJECT_KEY, LocalDateTime.now());
            existingFeedAsset = mediaAssetRepository.findByDerivedFrom_Id(primaryAsset.getId());
        }
        if (existingFeedAsset.isPresent()) {
            MediaAsset asset = existingFeedAsset.get();
            if (asset.getStatus() == MediaAssetStatus.READY) {
                validateManagedAsset(asset, primaryAsset.getOwnerUserId(), MediaDomain.PROFILE);
                return asset.getObjectKey();
            }
            if (!OwnerIdentity.isSameOwner(asset.getOwnerUserId(), primaryAsset.getOwnerUserId())
                    || asset.getDomain() != MediaDomain.PROFILE
                    || (asset.getStatus() != MediaAssetStatus.PENDING && asset.getStatus() != MediaAssetStatus.FINALIZING)) {
                throw new IllegalStateException("기존 프로필 feed 이미지 상태를 확인해주세요.");
            }
        }

        StoredObject storedObject = downloadStoredObject(MediaDomain.PROFILE, primaryAsset.getObjectKey());
        String originalFileName = StringUtils.hasText(primaryAsset.getOriginalFileName())
                ? primaryAsset.getOriginalFileName()
                : extractFileName(primaryAsset.getObjectKey());
        String contentType = resolveContentType(storedObject, originalFileName);
        ByteArrayMultipartFile file = new ByteArrayMultipartFile(originalFileName, contentType, storedObject.bytes());

        MediaAsset feedAsset = existingFeedAsset.orElseGet(() -> createBackfillAsset(
                primaryAsset.getOwnerUserId(), MediaDomain.PROFILE, originalFileName, contentType,
                storedObject.size(), imageUtil.getImageDimension(storedObject.bytes()), primaryAsset));
        String bucket = storageConfig.getProfileBucket();
        var claim = claimBackfill(feedAsset, bucket);
        try {
            ImageUtil.ProcessedImage feedImage = imageUtil.processFeedProfileImage(file, "media_backfill_profile_feed");
            ImageUtil.ImageDimension feedDimension = imageUtil.getImageDimension(feedImage.getBytes());
            String feedKey = MediaDomain.PROFILE.buildProfileFeedObjectKey(
                    primaryAsset.getOwnerUserId(),
                    primaryAsset.getId(),
                    claim.token(),
                    feedImage.getExtension());
            recordBackfillKeys(claim, feedKey, null);
            storageStrategy.uploadBytes(
                    feedImage.getBytes(),
                    feedImage.getContentType(),
                    bucket,
                    feedKey).block();
            completeBackfill(claim, new MediaFinalizeClaimService.FinalizedObject(feedKey,
                    feedImage.getContentType(), feedImage.getSize(), feedDimension.width(), feedDimension.height()), null);
            return feedKey;
        } catch (RuntimeException ex) {
            failBackfill(claim);
            throw ex;
        } catch (IOException ex) {
            failBackfill(claim);
            throw new IllegalStateException("프로필 feed derivative 복원 중 오류가 발생했습니다.", ex);
        }
    }

    private StoredObject downloadStoredObject(MediaDomain domain, String storagePath) {
        StoredObject storedObject = storageStrategy
                .download(domain.resolveBucket(storageConfig), storagePath)
                .block();
        if (storedObject == null || storedObject.bytes() == null || storedObject.bytes().length == 0) {
            throw new IllegalStateException("스토리지 객체를 읽을 수 없습니다: " + storagePath);
        }
        return storedObject;
    }

    private MediaAsset createBackfillAsset(
            Long userId,
            MediaDomain domain,
            String originalFileName,
            String contentType,
            long size,
            ImageUtil.ImageDimension dimension,
            MediaAsset derivedFrom) {
        return mediaAssetRepository.saveAndFlush(MediaAsset.builder()
                .ownerUserId(userId)
                .domain(domain)
                .status(MediaAssetStatus.PENDING)
                .originalFileName(originalFileName)
                .declaredContentType(contentType)
                .declaredBytes(size)
                .declaredWidth(dimension.width())
                .declaredHeight(dimension.height())
                .stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                .uploadExpiresAt(LocalDateTime.now())
                .derivedFrom(derivedFrom)
                .build());
    }

    private void validateManagedAsset(MediaAsset asset, Long userId, MediaDomain domain) {
        if (!OwnerIdentity.isSameOwner(asset.getOwnerUserId(), userId)) {
            throw new IllegalStateException("기존 미디어의 소유자가 현재 사용자와 일치하지 않습니다.");
        }
        if (asset.getDomain() != domain) {
            throw new IllegalStateException("기존 미디어의 도메인이 예상과 일치하지 않습니다.");
        }
        if (asset.getStatus() != MediaAssetStatus.READY) {
            throw new IllegalStateException("기존 미디어가 READY 상태가 아닙니다.");
        }
    }

    private MediaFinalizeClaimService.FinalizeClaim claimBackfill(MediaAsset asset, String bucket) {
        return finalizeClaimService.claim(asset.getOwnerUserId(), asset.getId(), bucket)
                .orElseThrow(() -> new IllegalStateException("Media backfill claim is unavailable"));
    }

    private void recordBackfillKeys(MediaFinalizeClaimService.FinalizeClaim claim, String key, String feedKey) {
        if (!finalizeClaimService.recordObjectKeys(claim, key, feedKey) || !finalizeClaimService.renew(claim)) {
            throw new IllegalStateException("Media backfill claim was lost before upload");
        }
    }

    private void completeBackfill(MediaFinalizeClaimService.FinalizeClaim claim,
            MediaFinalizeClaimService.FinalizedObject primary, MediaFinalizeClaimService.FinalizedObject feed) {
        if (!finalizeClaimService.renew(claim) || finalizeClaimService.complete(claim, primary, feed).isEmpty()) {
            throw new IllegalStateException("Media backfill claim was lost before publication");
        }
    }

    private void failBackfill(MediaFinalizeClaimService.FinalizeClaim claim) {
        try {
            finalizeAttemptCleanupService.cleanupAfterFailedFinalize(claim);
        } catch (RuntimeException ex) {
            log.warn("Backfill cleanup scheduling failed: assetId={}, error={}", claim.asset().getId(), ex.getClass().getSimpleName());
        }
        try {
            finalizeClaimService.release(claim);
        } catch (RuntimeException ex) {
            log.warn("Backfill claim release failed: assetId={}, error={}", claim.asset().getId(), ex.getClass().getSimpleName());
        }
    }

    private String resolveContentType(StoredObject storedObject, String fileNameOrPath) {
        if (storedObject != null && StringUtils.hasText(storedObject.contentType())) {
            return storedObject.contentType();
        }

        String extension = extractExtension(fileNameOrPath);
        return switch (extension) {
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "jpg", "jpeg" -> "image/jpeg";
            default -> "application/octet-stream";
        };
    }

    private String extractFileName(String storagePath) {
        if (!StringUtils.hasText(storagePath)) {
            return "legacy-upload.bin";
        }
        int separator = storagePath.lastIndexOf('/');
        return separator == -1 ? storagePath : storagePath.substring(separator + 1);
    }

    private String extractExtension(String fileNameOrPath) {
        if (!StringUtils.hasText(fileNameOrPath)) {
            return "";
        }
        String fileName = extractFileName(fileNameOrPath);
        int separator = fileName.lastIndexOf('.');
        if (separator == -1 || separator == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(separator + 1).toLowerCase(java.util.Locale.ROOT);
    }

    private List<MediaDomain> resolveDomains(Collection<MediaDomain> requestedDomains) {
        if (requestedDomains == null || requestedDomains.isEmpty()) {
            return List.of(MediaDomain.PROFILE, MediaDomain.DIARY, MediaDomain.SEAT_VIEW,
                    MediaDomain.CHEER, MediaDomain.CHAT);
        }

        Set<MediaDomain> deduped = java.util.EnumSet.copyOf(requestedDomains);
        return List.copyOf(deduped);
    }

    private List<MediaCleanupTarget> resolveCleanupTargets(Collection<MediaCleanupTarget> requestedTargets) {
        if (requestedTargets == null || requestedTargets.isEmpty()) {
            return List.of(MediaCleanupTarget.PENDING, MediaCleanupTarget.ORPHAN);
        }

        Set<MediaCleanupTarget> deduped = java.util.EnumSet.copyOf(requestedTargets);
        return List.copyOf(deduped);
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    record ProfilePromotionResult(String profileKey, String feedKey) {
    }
}
