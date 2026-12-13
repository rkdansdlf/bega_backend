package com.example.cheerboard.storage.service;

import com.example.BegaDiary.Repository.SeatViewPhotoRepository;
import com.example.cheerboard.retention.ReportEvidenceMediaRetentionRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageObjectKey;
import java.util.Comparator;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Conservative check for existing references; writers do not yet share a physical-object lock. */
@Service
@RequiredArgsConstructor
public class CheerPostPurgeReferenceGuard {
    private final ReportEvidenceMediaRetentionRepository retentionRepository;
    private final SeatViewPhotoRepository seatViewPhotos;
    private final StorageConfig storageConfig;

    public boolean hasOtherReferences(Long postId, String path) {
        String bucket = storageConfig.getCheerBucket();
        if (postId == null || path == null || path.isBlank() || bucket == null || bucket.isBlank()) {
            return true;
        }
        Set<String> keys = StorageObjectKey.aliases(bucket, path);
        String shortest = keys.stream().min(Comparator.comparingInt(String::length)).orElseThrow();
        if (shortest.isBlank()) return true;
        String substring = shortest.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        Long count = retentionRepository.countReferencesProtectingPostPurge(keys, postId, substring);
        return count == null || count > 0 || seatViewPhotos.existsByTrimmedStoragePathIn(keys)
                || seatViewPhotos.existsPossiblyReferencingStoragePath(shortest);
    }
}
