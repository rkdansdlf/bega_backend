package com.example.media.service;

import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.BegaDiary.Repository.SeatViewPhotoRepository;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.retention.ReportEvidenceMediaRetentionRepository;
import com.example.cheerboard.storage.repository.PostImageRepository;
import com.example.cheerboard.storage.strategy.StorageObjectKey;
import java.util.Comparator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Checks for committed references before physical cleanup. */
@Service
@RequiredArgsConstructor
public class MediaCleanupReferenceGuard {
    private final ReportEvidenceMediaRetentionRepository retention;
    private final SeatViewPhotoRepository seatViews;
    private final PostImageRepository images;
    private final UserRepository users;
    private final BegaDiaryRepository diaries;

    public boolean hasReference(String bucket, String path) {
        return hasReferenceOtherThanAsset(bucket, path, 0L);
    }

    public boolean hasReferenceOtherThanAsset(String bucket, String path, long assetId) {
        if (path == null || path.isBlank()) {
            return false;
        }
        if (bucket == null || bucket.isBlank()) {
            return true;
        }
        var aliases = StorageObjectKey.aliases(bucket, path);
        String shortest = aliases.stream().min(Comparator.comparingInt(String::length)).orElseThrow();
        if (shortest.isBlank()) {
            return true;
        }
        String substring = shortest.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        Long protectedReferences = retention.countReferencesProtectingMediaCleanup(aliases, substring, assetId);
        return protectedReferences == null || protectedReferences > 0
                || seatViews.existsByTrimmedStoragePathIn(aliases)
                || seatViews.existsPossiblyReferencingStoragePath(shortest)
                || images.countPossibleChatImageReferences(substring) != 0
                || users.countPossibleProfileImageReferences(substring) != 0
                || diaries.countPossiblePhotoReferences(substring) != 0;
    }
}
