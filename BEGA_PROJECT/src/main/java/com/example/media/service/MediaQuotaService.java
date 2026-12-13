package com.example.media.service;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.exception.MediaQuotaExceededException;
import com.example.media.repository.MediaAssetRepository;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.NotFoundBusinessException;
import com.example.media.dto.InitMediaUploadRequest;
import com.example.media.entity.MediaAsset;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class MediaQuotaService {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final MediaAssetRepository mediaAssetRepository;
    private final StorageConfig storageConfig;
    private final UserRepository userRepository;

    /** Serializes quota checks and commits the reservation before storage signing. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public MediaAsset reserveUpload(Long userId, InitMediaUploadRequest request) {
        userRepository.findByIdForWrite(userId)
                .orElseThrow(() -> new NotFoundBusinessException("USER_NOT_FOUND", "사용자를 찾을 수 없습니다."));
        assertWithinQuota(userId, request.domain(), request.contentLength());
        LocalDateTime expiresAt = LocalDateTime.now().plusSeconds(storageConfig.getMediaUploadUrlTtlSeconds());
        MediaAsset asset = mediaAssetRepository.saveAndFlush(MediaAsset.builder()
                .ownerUserId(userId).domain(request.domain()).status(MediaAssetStatus.PENDING)
                .originalFileName(request.fileName()).declaredContentType(request.contentType())
                .declaredBytes(request.contentLength()).declaredWidth(request.width()).declaredHeight(request.height())
                .stagingObjectKey("pending").uploadExpiresAt(expiresAt).build());
        asset.setStagingObjectKey(request.domain().buildStagingObjectKey(userId, asset.getId(), request.fileName()));
        return mediaAssetRepository.save(asset);
    }

    /** Retains a cleanup tombstone only when no upload URL was delivered. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void cancelUnissuedReservation(Long userId, Long assetId) {
        MediaAsset asset = mediaAssetRepository.findByIdForUpdate(assetId).orElse(null);
        if (asset == null || !Objects.equals(asset.getOwnerUserId(), userId)
                || asset.getStatus() != MediaAssetStatus.PENDING) return;
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime leaseUntil = now.plusMinutes(15);
        if (asset.getUploadExpiresAt() != null && asset.getUploadExpiresAt().plusMinutes(15).isAfter(leaseUntil)) {
            leaseUntil = asset.getUploadExpiresAt().plusMinutes(15);
        }
        asset.setStatus(MediaAssetStatus.DELETED);
        asset.setFinalizeToken(UUID.randomUUID().toString());
        asset.setFinalizeLeaseUntil(leaseUntil);
        asset.setFinalizeCleanupVerifiedAt(null);
    }

    static LocalDateTime startOfQuotaDay(Instant now, ZoneId persistenceZone) {
        return now.atZone(SEOUL)
                .toLocalDate()
                .atStartOfDay(SEOUL)
                .withZoneSameInstant(persistenceZone)
                .toLocalDateTime();
    }

    LocalDateTime currentQuotaDayStart() {
        return startOfQuotaDay(Instant.now(), ZoneId.systemDefault());
    }

    public void assertWithinQuota(Long userId, MediaDomain domain, long requestedBytes) {
        LocalDateTime startOfDay = currentQuotaDayStart();
        long usedBytes = mediaAssetRepository.sumDailyUsageBytes(
                userId,
                startOfDay,
                MediaAssetStatus.DELETED,
                MediaAsset.LEGACY_PROFILE_CLEANUP_CONTENT_TYPE);
        if (usedBytes + requestedBytes > storageConfig.getMediaDailyUploadBytesLimit()) {
            throw new MediaQuotaExceededException("일일 이미지 업로드 용량 한도를 초과했습니다.");
        }

        long usedCount = mediaAssetRepository.countDailyUsageAssets(
                userId,
                domain,
                startOfDay,
                MediaAssetStatus.DELETED,
                MediaAsset.LEGACY_PROFILE_CLEANUP_CONTENT_TYPE);
        if (usedCount >= resolveDailyCountLimit(domain)) {
            throw new MediaQuotaExceededException("일일 이미지 업로드 횟수 한도를 초과했습니다.");
        }
    }

    private int resolveDailyCountLimit(MediaDomain domain) {
        return switch (domain) {
            case PROFILE -> storageConfig.getMediaProfileDailyCountLimit();
            case DIARY, SEAT_VIEW -> storageConfig.getMediaDiaryDailyCountLimit();
            case CHEER -> storageConfig.getMediaCheerDailyCountLimit();
            case CHAT -> storageConfig.getMediaChatDailyCountLimit();
        };
    }
}
