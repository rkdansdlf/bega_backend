package com.example.media.service;

import com.example.common.exception.ServiceUnavailableBusinessException;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;

/** 계정 탈퇴와 엔티티 언링크에 따른 미디어 정리를 담당한다. 트랜잭션 경계는 {@link MediaUploadService}가 가진다. */
@RequiredArgsConstructor
class MediaAccountDeletionService {

    private static final int ACCOUNT_ASSET_CLEANUP_BATCH_SIZE = 100;
    private static final Set<MediaDomain> ACCOUNT_FINALIZATION_MEDIA_DOMAINS = Set.of(
            MediaDomain.PROFILE,
            MediaDomain.CHEER,
            MediaDomain.CHAT);

    private final MediaAssetRepository mediaAssetRepository;
    private final MediaFinalizeClaimService finalizeClaimService;
    private final MediaAssetLinkRepository mediaAssetLinkRepository;

    void unlinkEntityMedia(MediaDomain domain, Long entityId) {
        if (domain != null && entityId != null) {
            mediaAssetLinkRepository.deleteByDomainAndEntityId(domain, entityId);
        }
    }

    /**
     * Reserves owned objects for deletion after the surrounding account transaction commits.
     * Returns how many owned assets could not be claimed for a reason other than a cheer purge,
     * so the caller can keep the account's cleanup retry pending instead of reporting completion.
     */
    int deleteOwnedAssetsForAccount(Long userId, Set<Long> protectedCheerPostIds) {
        if (userId == null) {
            throw new IllegalArgumentException("A persisted account ID is required for media cleanup.");
        }
        Set<Long> protectedIds = protectedCheerPostIds == null ? Set.of() : protectedCheerPostIds;
        int unclaimedAssets = 0;
        long afterId = 0L;
        List<MediaAsset> batch;
        do {
            batch = mediaAssetRepository.findByOwnerUserIdAndIdGreaterThanOrderByIdAsc(
                    userId, afterId, PageRequest.of(0, ACCOUNT_ASSET_CLEANUP_BATCH_SIZE));
            for (MediaAsset asset : batch) {
                afterId = asset.getId();
                if (!userId.equals(asset.getOwnerUserId())
                        || !ACCOUNT_FINALIZATION_MEDIA_DOMAINS.contains(asset.getDomain())) {
                    continue;
                }
                MediaAsset derivedAsset = mediaAssetRepository.findByDerivedFrom_Id(asset.getId()).orElse(null);
                if (derivedAsset != null
                        && userId.equals(derivedAsset.getOwnerUserId())
                        && !ACCOUNT_FINALIZATION_MEDIA_DOMAINS.contains(derivedAsset.getDomain())) {
                    continue;
                }
                if (hasProtectedCheerLink(asset, protectedIds)
                        || (asset.getDerivedFrom() != null && hasProtectedCheerLink(asset.getDerivedFrom(), protectedIds))
                        || (derivedAsset != null && hasProtectedCheerLink(derivedAsset, protectedIds))) {
                    continue;
                }
                MediaFinalizeClaimService.FinalizeCleanupClaim cleanupClaim = finalizeClaimService
                        .claimOwnedAssetForAccountDeletion(asset, userId)
                        .orElse(null);
                if (cleanupClaim == null) {
                    failIfCheerPurgePending(asset.getId(), userId);
                    unclaimedAssets++;
                    continue;
                }
                mediaAssetLinkRepository.deleteByAssetId(asset.getId());
                // The parent claim fences a profile finalize from publishing a new derivative.
                // Re-read after the claim to catch a derivative committed between the page scan
                // and the parent claim.
                MediaAsset derivedAssetToDelete = mediaAssetRepository.findByDerivedFrom_Id(asset.getId())
                        .orElse(derivedAsset);
                if (derivedAssetToDelete != null
                        && userId.equals(derivedAssetToDelete.getOwnerUserId())
                        && ACCOUNT_FINALIZATION_MEDIA_DOMAINS.contains(derivedAssetToDelete.getDomain())
                        && !hasProtectedCheerLink(derivedAssetToDelete, protectedIds)) {
                    MediaFinalizeClaimService.FinalizeCleanupClaim derivedCleanupClaim = finalizeClaimService
                            .claimOwnedAssetForAccountDeletion(derivedAssetToDelete, userId)
                            .orElse(null);
                    if (derivedCleanupClaim != null) {
                        mediaAssetLinkRepository.deleteByAssetId(derivedAssetToDelete.getId());
                    } else {
                        failIfCheerPurgePending(derivedAssetToDelete.getId(), userId);
                        unclaimedAssets++;
                    }
                }
            }
        } while (batch.size() == ACCOUNT_ASSET_CLEANUP_BATCH_SIZE);
        return unclaimedAssets;
    }

    private void failIfCheerPurgePending(Long assetId, Long userId) {
        if (mediaAssetRepository.findByIdAndOwnerUserId(assetId, userId)
                .filter(asset -> asset.getStatus() == MediaAssetStatus.CHEER_PURGE_PENDING).isPresent()) {
            throw new ServiceUnavailableBusinessException(
                    "MEDIA_DELETION_IN_PROGRESS", "게시글 이미지 정리가 진행 중입니다. 잠시 후 다시 시도해 주세요.");
        }
    }

    private boolean hasProtectedCheerLink(MediaAsset asset, Set<Long> protectedCheerPostIds) {
        return mediaAssetLinkRepository.findById(asset.getId())
                .filter(link -> link.getDomain() == MediaDomain.CHEER)
                .map(link -> protectedCheerPostIds.contains(link.getEntityId()))
                .orElse(false);
    }
}
