package com.example.media.service;

import com.example.media.entity.MediaDomain;
import com.example.media.service.port.ChatMediaReferenceMaintenance;
import com.example.auth.repository.UserRepository;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import com.example.media.repository.MediaAssetRepository;

/** Commits a backfill reference and its media link in the same transaction. */
@Service
@RequiredArgsConstructor
public class MediaBackfillReferenceCommitService {
    private final ChatMediaReferenceMaintenance chat;
    private final MediaLinkService links;
    private final UserRepository users;
    private final BegaDiaryRepository diaries;
    private final MediaAssetRepository assets;
    private final jakarta.persistence.EntityManager entityManager;

    public record DiarySnapshot(Long id, Long ownerId, List<String> photoUrls) {}

    @Transactional(readOnly = true)
    public Page<DiarySnapshot> loadDiarySnapshots(Pageable pageable) {
        return diaries.findAllBy(pageable).map(diary -> new DiarySnapshot(
                diary.getId(), diary.getUser().getId(),
                diary.getPhotoUrls() == null ? List.of() : List.copyOf(diary.getPhotoUrls())));
    }

    @Transactional
    public void commitProfile(Long ownerId, String expectedPrimary, String expectedFeed,
            String primary, String feed, boolean managed) {
        commitProfile(ownerId, expectedPrimary, expectedFeed, primary, feed, managed, List.of());
    }

    @Transactional
    public void commitProfile(Long ownerId, String expectedPrimary, String expectedFeed,
            String primary, String feed, boolean managed, List<String> legacyCleanupKeys) {
        var user = users.findByIdForWrite(ownerId)
                .orElseThrow(() -> new IllegalStateException("Profile owner no longer exists"));
        entityManager.refresh(user, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (!Objects.equals(user.getProfileImageUrl(), expectedPrimary)
                || !Objects.equals(user.getProfileFeedImageUrl(), expectedFeed)) {
            throw new IllegalStateException("Profile images changed during backfill");
        }
        links.syncProfileLinks(ownerId, managed ? primary : null);
        if (!managed) {
            registerLegacyProfileCleanupAssets(ownerId, legacyCleanupKeys);
        }
        user.setProfileImageUrl(primary);
        user.setProfileFeedImageUrl(feed);
    }

    private void registerLegacyProfileCleanupAssets(Long ownerId, List<String> requestedKeys) {
        if (ownerId == null || requestedKeys == null || requestedKeys.isEmpty()) {
            return;
        }
        String ownedLegacyPrefix = "profiles/" + ownerId + "/";
        Set<String> keys = requestedKeys.stream()
                .filter(Objects::nonNull)
                .map(String::strip)
                .filter(key -> key.startsWith(ownedLegacyPrefix) && key.length() > ownedLegacyPrefix.length())
                .collect(Collectors.toSet());
        if (keys.isEmpty()) {
            return;
        }

        Set<String> alreadyTracked = assets.findByObjectKeyIn(keys).stream()
                .map(MediaAsset::getObjectKey)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        LocalDateTime now = LocalDateTime.now();
        keys.stream()
                .filter(key -> !alreadyTracked.contains(key))
                .sorted()
                .forEach(key -> assets.save(MediaAsset.builder()
                        .ownerUserId(ownerId)
                        .domain(MediaDomain.PROFILE)
                        .status(MediaAssetStatus.READY)
                        .declaredContentType("application/octet-stream")
                        .declaredBytes(0L)
                        .declaredWidth(0)
                        .declaredHeight(0)
                        .stagingObjectKey(MediaAsset.CLEARED_STAGING_OBJECT_KEY)
                        .objectKey(key)
                        .storedContentType(MediaAsset.LEGACY_PROFILE_CLEANUP_CONTENT_TYPE)
                        .uploadExpiresAt(now)
                        .build()));
    }

    @Transactional
    public void commitDiary(Long diaryId, Long ownerId, List<String> expected, List<String> paths, boolean managed) {
        var diary = diaries.findByIdForUpdate(diaryId)
                .orElseThrow(() -> new IllegalStateException("Diary no longer exists"));
        entityManager.refresh(diary, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (diary.getUser() == null || !Objects.equals(diary.getUser().getId(), ownerId)
                || diary.getPhotoUrls() == null || !Objects.equals(new java.util.ArrayList<>(diary.getPhotoUrls()), expected)) {
            throw new IllegalStateException("Diary images changed during backfill");
        }
        if (managed) links.syncDiaryLinks(diaryId, ownerId, paths);
        else links.unlinkEntity(MediaDomain.DIARY, diaryId);
        if (!Objects.equals(expected, paths)) {
            diary.getPhotoUrls().clear();
            diary.getPhotoUrls().addAll(paths);
        }
    }

    @Transactional
    public void commitChat(Long messageId, Long ownerId, String expectedPath, String newPath, boolean managed) {
        var current = chat.lockImageReference(messageId)
                .orElseThrow(() -> new IllegalStateException("Chat message no longer exists"));
        if (ownerId == null || !Objects.equals(current.senderId(), ownerId) || !Objects.equals(current.imageUrl(), expectedPath)) {
            throw new IllegalStateException("Chat image changed during backfill");
        }
        if (managed) links.syncChatLink(messageId, ownerId, newPath);
        else links.unlinkEntity(MediaDomain.CHAT, messageId);
        if (!Objects.equals(current.imageUrl(), newPath)) chat.updateImageReference(messageId, newPath);
    }
}
