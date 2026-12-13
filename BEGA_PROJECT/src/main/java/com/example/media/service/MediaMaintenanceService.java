package com.example.media.service;

import com.example.common.validation.OwnerIdentity;
import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.service.ImageService;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.cheerboard.storage.strategy.StoredObject;
import com.example.common.image.ImageUtil;
import com.example.media.dto.MediaBackfillDomainReport;
import com.example.media.dto.MediaBackfillIssueSample;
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
import com.example.media.service.port.ChatMediaReference;
import com.example.media.service.port.ChatMediaReferenceBatch;
import com.example.media.service.port.ChatMediaReferenceMaintenance;
import com.example.media.service.port.ChatMediaReferenceQuery;
import com.example.profile.storage.service.ProfileImageService;
import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
@Slf4j
public class MediaMaintenanceService {

    private static final int MAX_SAMPLE_LIMIT = 50;
    private static final int MAX_BATCH_SIZE = 1000;
    private static final int MAX_AFFECTED_SAMPLES = 10;

    private final MediaAssetRepository mediaAssetRepository;
    private final UserRepository userRepository;
    private final BegaDiaryRepository begaDiaryRepository;
    private final ChatMediaReferenceQuery chatMediaReferenceQuery;
    private final StorageStrategy storageStrategy;
    private final StorageConfig storageConfig;
    private final ProfileImageService profileImageService;
    private final ImageService imageService;
    private final ChatMediaReferenceMaintenance chatMediaReferenceMaintenance;
    private final MediaLinkService mediaLinkService;
    private final MediaObjectKeyGuard mediaObjectKeyGuard;
    private final MediaUploadService mediaUploadService;
    private final MediaFinalizeClaimService finalizeClaimService;
    private final MediaFinalizeAttemptCleanupService finalizeAttemptCleanupService;
    private final MediaBackfillReferenceCommitService backfillReferenceCommitService;
    private final ImageUtil imageUtil;

    public MediaSmokeReport runSmoke(int sampleLimit, Collection<MediaDomain> requestedDomains) {
        int normalizedSampleLimit = clamp(sampleLimit, 1, MAX_SAMPLE_LIMIT);
        List<MediaDomain> domainsToRun = resolveDomains(requestedDomains);
        List<MediaSmokeDomainReport> domains = domainsToRun.stream()
                .map(domain -> smokeDomain(domain, normalizedSampleLimit))
                .toList();
        boolean hasFailures = domains.stream().anyMatch(this::hasSmokeFailures);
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
                    case PROFILE -> backfillProfiles(apply, normalizedBatchSize);
                    case DIARY -> backfillDiaries(apply, normalizedBatchSize);
                    case SEAT_VIEW -> new MediaBackfillDomainReport(
                            "SEAT_VIEW", 0, 0, 0, 0, 0, 0, 0, List.of(), List.of(), List.of());
                    case CHAT -> backfillChats(apply, normalizedBatchSize, clearBrokenChatImages);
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

    private MediaSmokeDomainReport smokeDomain(MediaDomain domain, int sampleLimit) {
        Pageable pageable = PageRequest.of(0, sampleLimit, Sort.by(Sort.Direction.DESC, MediaAsset::getId));
        List<MediaAsset> assets = domain == MediaDomain.PROFILE
                ? mediaAssetRepository.findByDomainAndStatusAndDerivedFromIsNullOrderByIdDesc(
                        domain,
                        MediaAssetStatus.READY,
                        pageable)
                : mediaAssetRepository.findByDomainAndStatusOrderByIdDesc(domain, MediaAssetStatus.READY, pageable);

        int missingObjectCount = 0;
        int urlFailureCount = 0;
        int feedDerivativeMissingCount = 0;
        List<String> failedKeys = new ArrayList<>();

        for (MediaAsset asset : assets) {
            SmokeCheck primaryCheck = checkAsset(asset);
            if (primaryCheck.missingObject()) {
                missingObjectCount++;
                failedKeys.add(asset.getObjectKey());
            } else if (primaryCheck.urlFailure()) {
                urlFailureCount++;
                failedKeys.add(asset.getObjectKey());
            }

            if (domain == MediaDomain.PROFILE) {
                Optional<MediaAsset> feedAsset = mediaAssetRepository.findByDerivedFrom_Id(asset.getId());
                if (feedAsset.isEmpty()) {
                    feedDerivativeMissingCount++;
                    failedKeys.add(asset.getObjectKey() + " (feed_missing)");
                    continue;
                }

                SmokeCheck feedCheck = checkAsset(feedAsset.get());
                if (feedCheck.missingObject()) {
                    missingObjectCount++;
                    failedKeys.add(feedAsset.get().getObjectKey());
                } else if (feedCheck.urlFailure()) {
                    urlFailureCount++;
                    failedKeys.add(feedAsset.get().getObjectKey());
                }
            }
        }

        return new MediaSmokeDomainReport(
                domain,
                assets.size(),
                missingObjectCount,
                urlFailureCount,
                feedDerivativeMissingCount,
                failedKeys);
    }

    private MediaBackfillDomainReport backfillProfiles(boolean apply, int batchSize) {
        int scannedCount = 0;
        int normalizedCount = 0;
        int updatedCount = 0;
        int clearedCount = 0;
        int linkSyncedCount = 0;
        int legacyPathRetainedCount = 0;
        int manualReviewCount = 0;
        List<String> sampleNormalizedTargets = new ArrayList<>();
        List<String> sampleLegacyTargets = new ArrayList<>();
        List<String> sampleManualReviewTargets = new ArrayList<>();
        BackfillAudit audit = new BackfillAudit();

        Pageable pageable = PageRequest.of(0, batchSize, Sort.by(Sort.Direction.ASC, UserEntity::getId));
        while (true) {
            Page<UserEntity> page = userRepository.findAll(pageable);
            for (UserEntity user : page.getContent()) {
                scannedCount++;

                String rawProfile = normalizeBlank(user.getProfileImageUrl());
                String rawFeed = normalizeBlank(user.getProfileFeedImageUrl());
                String finalProfile = normalizeBlank(profileImageService.normalizeProfileStoragePath(rawProfile));
                String finalFeed = normalizeBlank(profileImageService.normalizeProfileStoragePath(rawFeed));
                boolean profileReadyForLink = false;
                boolean skipLinkSync = false;

                try {
                    ProfilePromotionResult promoted = promoteProfilePaths(user.getId(), finalProfile, finalFeed, apply);
                    finalProfile = promoted.profileKey();
                    finalFeed = promoted.feedKey();

                    if (StringUtils.hasText(finalProfile) && MediaDomain.PROFILE.isManagedPath(finalProfile)) {
                        Map<String, MediaAsset> readyAssets =
                                mediaLinkService.resolveReadyAssets(user.getId(), MediaDomain.PROFILE, List.of(finalProfile));
                        MediaAsset primaryAsset = readyAssets.get(finalProfile);
                        if (primaryAsset != null) {
                            finalProfile = primaryAsset.getObjectKey();
                            finalFeed = mediaAssetRepository.findByDerivedFrom_Id(primaryAsset.getId())
                                    .map(MediaAsset::getObjectKey)
                                    .orElse(finalFeed);
                            linkSyncedCount++;
                            profileReadyForLink = true;
                        }
                    }
                } catch (RuntimeException ex) {
                    skipLinkSync = true;
                    if (apply) {
                        manualReviewCount++;
                        addSample(sampleManualReviewTargets, "userId=" + user.getId() + ":" + ex.getMessage());
                    }
                    log.warn("Profile media backfill skipped: userId={}, reason={}", user.getId(), ex.getMessage());
                }

                if (!apply) {
                    auditProfileDryRun(user.getId(), finalProfile, finalFeed, audit);
                }

                if (StringUtils.hasText(finalProfile) && !MediaDomain.PROFILE.isManagedPath(finalProfile)) {
                    legacyPathRetainedCount++;
                    addSample(sampleLegacyTargets, "userId=" + user.getId() + ":" + finalProfile);
                }

                if (!StringUtils.hasText(finalProfile) && StringUtils.hasText(finalFeed)) {
                    manualReviewCount++;
                }

                boolean changed = !Objects.equals(user.getProfileImageUrl(), finalProfile)
                        || !Objects.equals(user.getProfileFeedImageUrl(), finalFeed);
                if (!apply && changed) {
                    normalizedCount++;
                    addSample(sampleNormalizedTargets, "userId=" + user.getId() + ":" + safeJoin(finalProfile, finalFeed));
                }

                if (apply && !skipLinkSync) {
                    try {
                        backfillReferenceCommitService.commitProfile(user.getId(), user.getProfileImageUrl(),
                                user.getProfileFeedImageUrl(), finalProfile, finalFeed, profileReadyForLink);
                        if (changed) {
                            updatedCount++;
                            normalizedCount++;
                            addSample(sampleNormalizedTargets, "userId=" + user.getId() + ":" + safeJoin(finalProfile, finalFeed));
                        }
                    } catch (RuntimeException ex) {
                        if (profileReadyForLink) linkSyncedCount--;
                        manualReviewCount++;
                        addSample(sampleManualReviewTargets, "userId=" + user.getId() + ":commit-conflict");
                        log.warn("Profile media backfill commit failed: userId={}, error={}",
                                user.getId(), ex.getClass().getSimpleName());
                    }
                }
            }

            if (!page.hasNext()) {
                break;
            }
            pageable = page.nextPageable();
        }

        return new MediaBackfillDomainReport(
                "PROFILE",
                scannedCount,
                normalizedCount,
                updatedCount,
                clearedCount,
                linkSyncedCount,
                legacyPathRetainedCount,
                manualReviewCount + audit.manualReviewCount(),
                sampleNormalizedTargets,
                sampleLegacyTargets,
                sampleManualReviewTargets,
                audit.counts(),
                audit.samples());
    }

    private MediaBackfillDomainReport backfillDiaries(boolean apply, int batchSize) {
        int scannedCount = 0;
        int normalizedCount = 0;
        int updatedCount = 0;
        int clearedCount = 0;
        int linkSyncedCount = 0;
        int legacyPathRetainedCount = 0;
        int manualReviewCount = 0;
        List<String> sampleNormalizedTargets = new ArrayList<>();
        List<String> sampleLegacyTargets = new ArrayList<>();
        List<String> sampleManualReviewTargets = new ArrayList<>();
        BackfillAudit audit = new BackfillAudit();

        Pageable pageable = PageRequest.of(0, batchSize, Sort.by(Sort.Direction.ASC, BegaDiary::getId));
        while (true) {
            Page<MediaBackfillReferenceCommitService.DiarySnapshot> page = backfillReferenceCommitService.loadDiarySnapshots(pageable);
            for (MediaBackfillReferenceCommitService.DiarySnapshot diary : page.getContent()) {
                scannedCount++;

                List<String> rawPaths = diary.photoUrls();
                List<String> finalPaths = imageService.normalizeDiaryStoragePaths(rawPaths);
                boolean diaryReadyForLink = false;
                boolean skipLinkSync = false;

                try {
                    if (apply) {
                        finalPaths = finalPaths.stream()
                                .map(path -> promoteManagedStoragePath(diary.ownerId(), MediaDomain.DIARY, path))
                                .toList();
                    }

                    List<String> managedKeys = managedKeys(finalPaths, MediaDomain.DIARY);
                    if (!managedKeys.isEmpty()) {
                        mediaLinkService.resolveReadyAssets(diary.ownerId(), MediaDomain.DIARY, finalPaths);
                        linkSyncedCount++;
                        diaryReadyForLink = true;
                    }
                } catch (RuntimeException ex) {
                    skipLinkSync = true;
                    if (apply) {
                        manualReviewCount++;
                        addSample(sampleManualReviewTargets, "diaryId=" + diary.id() + ":" + ex.getMessage());
                    }
                    log.warn("Diary media backfill skipped: diaryId={}, reason={}", diary.id(), ex.getMessage());
                }

                if (!apply) {
                    auditDiaryDryRun(diary.id(), diary.ownerId(), finalPaths, audit);
                }

                legacyPathRetainedCount += countLegacyPaths(finalPaths, MediaDomain.DIARY);
                collectLegacySamples(sampleLegacyTargets, "diaryId=" + diary.id(), finalPaths, MediaDomain.DIARY);

                if (!apply && !Objects.equals(rawPaths, finalPaths)) {
                    normalizedCount++;
                    addSample(sampleNormalizedTargets, "diaryId=" + diary.id() + ":" + String.join(",", finalPaths));
                }

                if (apply && !skipLinkSync) {
                    try {
                        backfillReferenceCommitService.commitDiary(diary.id(), diary.ownerId(), rawPaths,
                                finalPaths, diaryReadyForLink);
                        if (!Objects.equals(rawPaths, finalPaths)) {
                            updatedCount++;
                            normalizedCount++;
                            addSample(sampleNormalizedTargets, "diaryId=" + diary.id() + ":" + String.join(",", finalPaths));
                        }
                    } catch (RuntimeException ex) {
                        if (diaryReadyForLink) linkSyncedCount--;
                        manualReviewCount++;
                        addSample(sampleManualReviewTargets, "diaryId=" + diary.id() + ":commit-conflict");
                        log.warn("Diary media backfill commit failed: diaryId={}, error={}",
                                diary.id(), ex.getClass().getSimpleName());
                    }
                }
            }

            if (!page.hasNext()) {
                break;
            }
            pageable = page.nextPageable();
        }

        return new MediaBackfillDomainReport(
                "DIARY",
                scannedCount,
                normalizedCount,
                updatedCount,
                clearedCount,
                linkSyncedCount,
                legacyPathRetainedCount,
                manualReviewCount + audit.manualReviewCount(),
                sampleNormalizedTargets,
                sampleLegacyTargets,
                sampleManualReviewTargets,
                audit.counts(),
                audit.samples());
    }

    private MediaBackfillDomainReport backfillChats(boolean apply, int batchSize, boolean clearBrokenChatImages) {
        int scannedCount = 0;
        int normalizedCount = 0;
        int updatedCount = 0;
        int clearedCount = 0;
        int linkSyncedCount = 0;
        int legacyPathRetainedCount = 0;
        int manualReviewCount = 0;
        List<String> sampleNormalizedTargets = new ArrayList<>();
        List<String> sampleLegacyTargets = new ArrayList<>();
        List<String> sampleManualReviewTargets = new ArrayList<>();
        BackfillAudit audit = new BackfillAudit();

        int pageIndex = 0;
        while (true) {
            ChatMediaReferenceBatch batch = chatMediaReferenceQuery.loadBatch(pageIndex, batchSize);
            for (ChatMediaReference message : batch.references()) {
                scannedCount++;

                String rawImage = normalizeBlank(message.imageUrl());
                String finalImage = normalizeBlank(chatMediaReferenceMaintenance.normalizeStoragePath(rawImage));
                boolean chatReadyForLink = false;
                boolean skipLinkSync = false;
                boolean clearedBrokenReference = false;

                try {
                    if (apply) {
                        finalImage = normalizeBlank(promoteManagedStoragePath(message.senderId(), MediaDomain.CHAT, finalImage));
                    }

                    if (StringUtils.hasText(finalImage) && MediaDomain.CHAT.isManagedPath(finalImage)) {
                        mediaLinkService.resolveReadyAssets(message.senderId(), MediaDomain.CHAT, List.of(finalImage));
                        linkSyncedCount++;
                        chatReadyForLink = true;
                    }
                } catch (RuntimeException ex) {
                    skipLinkSync = true;
                    String reviewMessage = "messageId=" + message.messageId() + ":" + ex.getMessage();
                    if (shouldClearBrokenLegacyChatImage(apply, clearBrokenChatImages, finalImage, ex)) {
                        finalImage = null;
                        clearedBrokenReference = true;
                        skipLinkSync = false;
                    } else {
                        if (apply) {
                            manualReviewCount++;
                            addSample(sampleManualReviewTargets, reviewMessage);
                        }
                    }
                    log.warn("Chat media backfill skipped: messageId={}, reason={}",
                            message.messageId(), ex.getMessage());
                }

                if (!apply) {
                    auditChatDryRun(message.messageId(), message.senderId(), finalImage, audit);
                }

                if (StringUtils.hasText(finalImage) && !MediaDomain.CHAT.isManagedPath(finalImage)) {
                    legacyPathRetainedCount++;
                    addSample(sampleLegacyTargets, "messageId=" + message.messageId() + ":" + finalImage);
                }

                if (!apply && !Objects.equals(message.imageUrl(), finalImage)) {
                    normalizedCount++;
                    addSample(sampleNormalizedTargets, "messageId=" + message.messageId() + ":" + finalImage);
                }

                if (apply && !skipLinkSync) {
                    try {
                        backfillReferenceCommitService.commitChat(message.messageId(), message.senderId(),
                                message.imageUrl(), finalImage, chatReadyForLink);
                        if (!Objects.equals(message.imageUrl(), finalImage)) {
                            updatedCount++;
                            normalizedCount++;
                            if (clearedBrokenReference) clearedCount++;
                            addSample(sampleNormalizedTargets, "messageId=" + message.messageId() + ":"
                                    + (clearedBrokenReference ? "(cleared broken legacy chat image)" : finalImage));
                        }
                    } catch (RuntimeException ex) {
                        if (chatReadyForLink) linkSyncedCount--;
                        manualReviewCount++;
                        addSample(sampleManualReviewTargets, "messageId=" + message.messageId() + ":commit-conflict");
                        log.warn("Chat media backfill commit failed: messageId={}, error={}",
                                message.messageId(), ex.getClass().getSimpleName());
                    }
                }
            }

            if (!batch.hasNext()) {
                break;
            }
            pageIndex++;
        }

        return new MediaBackfillDomainReport(
                "CHAT",
                scannedCount,
                normalizedCount,
                updatedCount,
                clearedCount,
                linkSyncedCount,
                legacyPathRetainedCount,
                manualReviewCount + audit.manualReviewCount(),
                sampleNormalizedTargets,
                sampleLegacyTargets,
                sampleManualReviewTargets,
                audit.counts(),
                audit.samples());
    }

    private void auditProfileDryRun(Long userId, String profilePath, String feedPath, BackfillAudit audit) {
        auditProfilePath("userId=" + userId + ":profile", userId, profilePath, false, audit);
        auditProfilePath("userId=" + userId + ":feed", userId, feedPath, true, audit);
    }

    private void auditProfilePath(
            String subject,
            Long userId,
            String storagePath,
            boolean allowFeedPath,
            BackfillAudit audit) {
        if (!StringUtils.hasText(storagePath)) {
            return;
        }
        if (isExternalUrl(storagePath)) {
            audit.record("EXTERNAL_PROFILE_URL_RETAINED", subject, storagePath, "external profile URL retained");
            return;
        }
        if (MediaDomain.PROFILE.isManagedPath(storagePath)) {
            MediaObjectKeyGuard.KeyDecision decision =
                    mediaObjectKeyGuard.evaluateProfileReadKey(storagePath, userId, allowFeedPath);
            recordRejectedDecision(decision, subject, storagePath, audit);
            return;
        }
        if (storagePath.startsWith("profiles/")) {
            MediaObjectKeyGuard.KeyDecision decision = allowFeedPath
                    ? mediaObjectKeyGuard.evaluateProfileReadKey(storagePath, userId, true)
                    : mediaObjectKeyGuard.evaluateProfileWriteKey(storagePath, userId);
            recordDecision(decision, subject, storagePath, MediaDomain.PROFILE, audit);
            return;
        }
        audit.recordManual("UNSUPPORTED_KEY", subject, storagePath, "unsupported profile storage key");
    }

    private void auditDiaryDryRun(Long diaryId, Long ownerUserId, Collection<String> storagePaths, BackfillAudit audit) {
        if (storagePaths == null || storagePaths.isEmpty()) {
            return;
        }
        for (String storagePath : storagePaths) {
            String subject = "diaryId=" + diaryId;
            if (!StringUtils.hasText(storagePath)) {
                continue;
            }
            if (MediaDomain.DIARY.isManagedPath(storagePath)) {
                MediaObjectKeyGuard.KeyDecision decision =
                        mediaObjectKeyGuard.evaluateDiaryReadKey(storagePath, ownerUserId, diaryId);
                recordRejectedDecision(decision, subject, storagePath, audit);
                continue;
            }
            if (storagePath.startsWith("diary/")) {
                MediaObjectKeyGuard.KeyDecision decision =
                        mediaObjectKeyGuard.evaluateDiaryReadKey(storagePath, ownerUserId, diaryId);
                recordDecision(decision, subject, storagePath, MediaDomain.DIARY, audit);
                continue;
            }
            audit.recordManual("UNSUPPORTED_KEY", subject, storagePath, "unsupported diary storage key");
        }
    }

    private void auditChatDryRun(Long messageId, Long senderId, String storagePath, BackfillAudit audit) {
        if (!StringUtils.hasText(storagePath)) {
            return;
        }
        String subject = "messageId=" + messageId;
        if (MediaDomain.CHAT.isManagedPath(storagePath)) {
            MediaObjectKeyGuard.KeyDecision decision =
                    mediaObjectKeyGuard.evaluateChatReadKey(storagePath, senderId);
            recordRejectedDecision(decision, subject, storagePath, audit);
            return;
        }
        if (storagePath.startsWith("chat/")) {
            MediaObjectKeyGuard.KeyDecision decision =
                    mediaObjectKeyGuard.evaluateChatReadKey(storagePath, senderId);
            recordDecision(decision, subject, storagePath, MediaDomain.CHAT, audit);
            return;
        }
        audit.recordManual("UNSUPPORTED_KEY", subject, storagePath, "unsupported chat storage key");
    }

    private void recordDecision(
            MediaObjectKeyGuard.KeyDecision decision,
            String subject,
            String storagePath,
            MediaDomain domain,
            BackfillAudit audit) {
        if (decision.allowed()) {
            audit.record(decision.reason().name(), subject, storagePath, "legacy key retained");
            auditLegacyObjectExists(domain, subject, storagePath, audit);
            return;
        }
        recordRejectedDecision(decision, subject, storagePath, audit);
    }

    private void recordRejectedDecision(
            MediaObjectKeyGuard.KeyDecision decision,
            String subject,
            String storagePath,
            BackfillAudit audit) {
        if (decision.allowed() || decision.reason() == MediaObjectKeyGuard.DecisionReason.BLANK) {
            return;
        }
        audit.recordManual(decision.reason().name(), subject, storagePath, "media key guard rejected key");
    }

    private void auditLegacyObjectExists(
            MediaDomain domain,
            String subject,
            String storagePath,
            BackfillAudit audit) {
        try {
            boolean exists = Boolean.TRUE.equals(storageStrategy.exists(domain.resolveBucket(storageConfig), storagePath).block());
            if (!exists) {
                audit.recordManual("LEGACY_OBJECT_MISSING", subject, storagePath, "storage object missing");
            }
        } catch (RuntimeException ex) {
            audit.recordManual("LEGACY_OBJECT_MISSING", subject, storagePath, ex.getMessage());
        }
    }

    private SmokeCheck checkAsset(MediaAsset asset) {
        String bucket = asset.getDomain().resolveBucket(storageConfig);
        try {
            boolean exists = Boolean.TRUE.equals(storageStrategy.exists(bucket, asset.getObjectKey()).block());
            if (!exists) {
                return new SmokeCheck(true, false);
            }

            String url = storageStrategy
                    .getUrl(bucket, asset.getObjectKey(), storageConfig.getSignedUrlTtlSeconds())
                    .block();
            return new SmokeCheck(false, !StringUtils.hasText(url));
        } catch (RuntimeException ex) {
            log.warn("Media smoke check failed: assetId={}, key={}, reason={}",
                    asset.getId(), asset.getObjectKey(), ex.getMessage());
            return new SmokeCheck(false, true);
        }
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

    private boolean isLegacyInternalPath(MediaDomain domain, String storagePath) {
        if (!StringUtils.hasText(storagePath)) {
            return false;
        }

        return switch (domain) {
            case PROFILE -> storagePath.startsWith("profiles/");
            case DIARY -> storagePath.startsWith("diary/");
            case SEAT_VIEW -> false;
            case CHAT -> storagePath.startsWith("chat/");
            case CHEER -> false;
        };
    }

    private boolean isExternalUrl(String storagePath) {
        if (!StringUtils.hasText(storagePath)) {
            return false;
        }
        String normalized = storagePath.strip().toLowerCase(java.util.Locale.ROOT);
        return normalized.startsWith("http://") || normalized.startsWith("https://");
    }

    private boolean shouldClearBrokenLegacyChatImage(
            boolean apply,
            boolean clearBrokenChatImages,
            String storagePath,
            RuntimeException exception) {
        if (!apply || !clearBrokenChatImages || !isLegacyInternalPath(MediaDomain.CHAT, storagePath)) {
            return false;
        }
        String message = exception.getMessage();
        if (!StringUtils.hasText(message)) {
            return false;
        }
        return message.contains("이미지 치수 확인 실패")
                || message.contains("이미지 데이터를 읽을 수 없습니다")
                || message.contains("스토리지 객체를 읽을 수 없습니다");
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

    private List<String> managedKeys(Collection<String> values, MediaDomain domain) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }

        List<String> managedKeys = new ArrayList<>();
        for (String value : values) {
            if (StringUtils.hasText(value) && domain.isManagedPath(value)) {
                managedKeys.add(value);
            }
        }
        return managedKeys;
    }

    private int countLegacyPaths(Collection<String> values, MediaDomain domain) {
        if (values == null || values.isEmpty()) {
            return 0;
        }

        int count = 0;
        for (String value : values) {
            if (StringUtils.hasText(value) && !domain.isManagedPath(value)) {
                count++;
            }
        }
        return count;
    }

    private boolean hasSmokeFailures(MediaSmokeDomainReport report) {
        return report.missingObjectCount() > 0
                || report.urlFailureCount() > 0
                || report.feedDerivativeMissingCount() > 0;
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

    private void addSample(List<String> target, String value) {
        if (!StringUtils.hasText(value) || target.size() >= MAX_AFFECTED_SAMPLES) {
            return;
        }
        target.add(value);
    }

    private void collectLegacySamples(
            List<String> target,
            String prefix,
            Collection<String> values,
            MediaDomain domain) {
        if (values == null || values.isEmpty()) {
            return;
        }
        for (String value : values) {
            if (StringUtils.hasText(value) && !domain.isManagedPath(value)) {
                addSample(target, prefix + ":" + value);
            }
        }
    }

    private String safeJoin(String primary, String secondary) {
        if (StringUtils.hasText(primary) && StringUtils.hasText(secondary)) {
            return primary + "," + secondary;
        }
        if (StringUtils.hasText(primary)) {
            return primary;
        }
        if (StringUtils.hasText(secondary)) {
            return secondary;
        }
        return "";
    }

    private String normalizeBlank(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.strip();
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private record ProfilePromotionResult(String profileKey, String feedKey) {
    }

    private record SmokeCheck(boolean missingObject, boolean urlFailure) {
    }

    private static final class BackfillAudit {
        private final Map<String, Integer> counts = new LinkedHashMap<>();
        private final List<MediaBackfillIssueSample> samples = new ArrayList<>();
        private int manualReviewCount;

        void record(String type, String subject, String objectKey, String detail) {
            counts.merge(type, 1, Integer::sum);
            addSample(type, subject, objectKey, detail);
        }

        void recordManual(String type, String subject, String objectKey, String detail) {
            manualReviewCount++;
            record(type, subject, objectKey, detail);
        }

        int manualReviewCount() {
            return manualReviewCount;
        }

        Map<String, Integer> counts() {
            return Map.copyOf(counts);
        }

        List<MediaBackfillIssueSample> samples() {
            return List.copyOf(samples);
        }

        private void addSample(String type, String subject, String objectKey, String detail) {
            if (samples.size() >= MAX_AFFECTED_SAMPLES) {
                return;
            }
            samples.add(new MediaBackfillIssueSample(type, subject, objectKey, detail));
        }
    }
}
