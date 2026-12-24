package com.example.media.service;

import static com.example.media.service.MediaBackfillAuditSupport.addSample;
import static com.example.media.service.MediaBackfillAuditSupport.collectLegacySamples;
import static com.example.media.service.MediaBackfillAuditSupport.countLegacyPaths;
import static com.example.media.service.MediaBackfillAuditSupport.managedKeys;
import static com.example.media.service.MediaBackfillAuditSupport.normalizeBlank;
import static com.example.media.service.MediaBackfillAuditSupport.safeJoin;
import static com.example.media.service.MediaBackfillAuditSupport.shouldClearBrokenLegacyChatImage;

import com.example.BegaDiary.Entity.BegaDiary;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.service.ImageService;
import com.example.media.dto.MediaBackfillDomainReport;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetRepository;
import com.example.media.service.port.ChatMediaReference;
import com.example.media.service.port.ChatMediaReferenceBatch;
import com.example.media.service.port.ChatMediaReferenceMaintenance;
import com.example.media.service.port.ChatMediaReferenceQuery;
import com.example.profile.storage.service.ProfileImageService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 프로필·직관일지·채팅 도메인별 미디어 백필 배치 실행 전담 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MediaDomainBackfillService {

    interface LegacyPromotionSupport {
        MediaMaintenanceService.ProfilePromotionResult promoteProfilePaths(
                Long userId,
                String profilePath,
                String feedPath,
                boolean allowLegacyMigration);

        String promoteManagedStoragePath(Long userId, MediaDomain domain, String storagePath);
    }

    private final MediaAssetRepository mediaAssetRepository;
    private final UserRepository userRepository;
    private final ChatMediaReferenceQuery chatMediaReferenceQuery;
    private final ProfileImageService profileImageService;
    private final ImageService imageService;
    private final ChatMediaReferenceMaintenance chatMediaReferenceMaintenance;
    private final MediaLinkService mediaLinkService;
    private final MediaBackfillReferenceCommitService backfillReferenceCommitService;
    private final MediaBackfillAuditSupport auditSupport;

    MediaBackfillDomainReport backfillProfiles(boolean apply, int batchSize, LegacyPromotionSupport promotionSupport) {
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
        MediaBackfillAuditSupport.BackfillAudit audit = new MediaBackfillAuditSupport.BackfillAudit();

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
                    MediaMaintenanceService.ProfilePromotionResult promoted = promotionSupport.promoteProfilePaths(user.getId(), finalProfile, finalFeed, apply);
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
                    auditSupport.auditProfileDryRun(user.getId(), finalProfile, finalFeed, audit);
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

    MediaBackfillDomainReport backfillDiaries(boolean apply, int batchSize, LegacyPromotionSupport promotionSupport) {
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
        MediaBackfillAuditSupport.BackfillAudit audit = new MediaBackfillAuditSupport.BackfillAudit();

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
                                .map(path -> promotionSupport.promoteManagedStoragePath(diary.ownerId(), MediaDomain.DIARY, path))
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
                    auditSupport.auditDiaryDryRun(diary.id(), diary.ownerId(), finalPaths, audit);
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

    MediaBackfillDomainReport backfillChats(boolean apply, int batchSize, boolean clearBrokenChatImages, LegacyPromotionSupport promotionSupport) {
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
        MediaBackfillAuditSupport.BackfillAudit audit = new MediaBackfillAuditSupport.BackfillAudit();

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
                        finalImage = normalizeBlank(promotionSupport.promoteManagedStoragePath(message.senderId(), MediaDomain.CHAT, finalImage));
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
                    auditSupport.auditChatDryRun(message.messageId(), message.senderId(), finalImage, audit);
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
}
