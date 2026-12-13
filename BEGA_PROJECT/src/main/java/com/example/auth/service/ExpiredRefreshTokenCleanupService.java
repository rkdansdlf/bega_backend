package com.example.auth.service;

import com.example.auth.repository.RefreshRepository;
import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
public class ExpiredRefreshTokenCleanupService {

    private final RefreshRepository refreshRepository;
    private final int batchSize;
    private final int maxBatches;

    public ExpiredRefreshTokenCleanupService(
            RefreshRepository refreshRepository,
            @Value("${app.auth.refresh-token.cleanup-batch-size:500}") int batchSize,
            @Value("${app.auth.refresh-token.cleanup-max-batches:10}") int maxBatches) {
        this.refreshRepository = refreshRepository;
        this.batchSize = Math.max(1, batchSize);
        this.maxBatches = Math.max(1, maxBatches);
    }

    @Scheduled(cron = "${app.auth.refresh-token.cleanup-cron:0 20 * * * *}", zone = "UTC")
    @Transactional
    public int cleanupExpiredRefreshTokens() {
        LocalDateTime cutoff = LocalDateTime.now();
        PageRequest page = PageRequest.of(0, batchSize);
        int totalDeleted = 0;

        for (int batch = 0; batch < maxBatches; batch++) {
            List<Long> expiredIds = refreshRepository.findExpiredTokenIds(cutoff, page);
            if (expiredIds.isEmpty()) {
                break;
            }

            List<Long> boundedIds = expiredIds.size() > batchSize
                    ? expiredIds.subList(0, batchSize)
                    : expiredIds;
            int deletedInBatch = refreshRepository.deleteExpiredByIds(boundedIds, cutoff);
            totalDeleted += deletedInBatch;

            if (boundedIds.size() < batchSize) {
                break;
            }
        }

        if (totalDeleted > 0) {
            log.info("Cleaned up expired refresh sessions count={}", totalDeleted);
        }
        return totalDeleted;
    }
}
