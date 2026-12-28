package com.example.media.service;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.media.dto.MediaSmokeDomainReport;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetStatus;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 미디어 도메인별 스모크 점검(스토리지 존재 여부 및 Signed URL 생성 확인) 전담 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MediaSmokeService {

    private final MediaAssetRepository mediaAssetRepository;
    private final StorageStrategy storageStrategy;
    private final StorageConfig storageConfig;

    MediaSmokeDomainReport smokeDomain(MediaDomain domain, int sampleLimit) {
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

    boolean hasSmokeFailures(MediaSmokeDomainReport report) {
        return report.missingObjectCount() > 0
                || report.urlFailureCount() > 0
                || report.feedDerivativeMissingCount() > 0;
    }

    private record SmokeCheck(boolean missingObject, boolean urlFailure) {
    }
}
