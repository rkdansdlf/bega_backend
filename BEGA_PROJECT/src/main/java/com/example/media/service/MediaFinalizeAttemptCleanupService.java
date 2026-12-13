package com.example.media.service;

import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.media.entity.MediaFinalizeAttempt;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Reconciles immutable per-attempt object keys, including keys written after a prior delete check. */
@Service
@RequiredArgsConstructor
@Slf4j
public class MediaFinalizeAttemptCleanupService {

    private static final int MAX_CLEANUPS_PER_RUN = 500;

    private final MediaFinalizeClaimService claimService;
    private final StorageStrategy storageStrategy;
    private final MediaCleanupReferenceGuard cleanupReferences;

    public int cleanupDueAttempts() {
        return cleanupDueAttempts(LocalDateTime::now);
    }

    int cleanupDueAttempts(LocalDateTime now) {
        return cleanupDueAttempts(() -> now);
    }

    int cleanupDueAttempts(Supplier<LocalDateTime> clock) {
        LocalDateTime dueCutoff = clock.get();
        Set<String> attemptedIds = new HashSet<>();
        while (attemptedIds.size() < MAX_CLEANUPS_PER_RUN) {
            List<String> attemptIds = claimService.findDueAttemptCleanupIds(dueCutoff, Set.copyOf(attemptedIds));
            if (attemptIds.isEmpty()) {
                break;
            }

            for (String attemptId : attemptIds) {
                attemptedIds.add(attemptId);
                try {
                    cleanup(attemptId, clock, false);
                } catch (RuntimeException exception) {
                    log.warn("Scheduled finalize attempt cleanup failed: attemptId={}, cause={}",
                            attemptId, exception.getClass().getSimpleName());
                }
                if (attemptedIds.size() >= MAX_CLEANUPS_PER_RUN) {
                    break;
                }
            }
        }
        return attemptedIds.size();
    }

    public boolean cleanupForAsset(Long assetId) {
        LocalDateTime dueCutoff = LocalDateTime.now();
        String afterId = null;
        for (;;) {
            List<String> attemptIds = claimService.findAttemptCleanupIdsForAsset(assetId, dueCutoff, afterId);
            if (attemptIds.isEmpty()) {
                break;
            }
            for (String attemptId : attemptIds) {
                cleanup(attemptId, LocalDateTime::now, true);
            }
            afterId = attemptIds.getLast();
        }
        return !claimService.hasOutstandingAttemptCleanup(assetId);
    }

    public boolean cleanupAfterFailedFinalize(MediaFinalizeClaimService.FinalizeClaim claim) {
        claimService.markAttemptCleanupRequired(claim);
        return cleanup(claim.token(), LocalDateTime::now, true);
    }

    private boolean cleanup(String attemptId, Supplier<LocalDateTime> clock, boolean force) {
        LocalDateTime claimedAt = clock.get();
        Optional<MediaFinalizeClaimService.FinalizeAttemptCleanupClaim> claim = force
                ? claimService.claimAttemptCleanupForAsset(attemptId, claimedAt)
                : claimService.claimDueAttemptCleanup(attemptId, claimedAt);
        if (claim.isEmpty()) {
            return false;
        }

        MediaFinalizeAttempt attempt = claim.get().attempt();
        boolean absent = deleteAndConfirmAbsent(attempt, attempt.getObjectKey(), clock);
        absent &= deleteAndConfirmAbsent(attempt, attempt.getFeedObjectKey(), clock);
        LocalDateTime finishedAt = clock.get();
        boolean verified = absent && leaseIsValid(attempt, finishedAt);
        return claimService.finishAttemptCleanup(claim.get(), verified, finishedAt) && verified;
    }

    private boolean deleteAndConfirmAbsent(MediaFinalizeAttempt attempt, String objectKey, Supplier<LocalDateTime> clock) {
        if (objectKey == null || objectKey.isBlank()) {
            return true;
        }
        try {
            if (!leaseIsValid(attempt, clock.get())
                    || cleanupReferences.hasReference(attempt.getBucketName(), objectKey)
                    || !leaseIsValid(attempt, clock.get())) {
                return false;
            }
            storageStrategy.deleteChecked(attempt.getBucketName(), objectKey).block();
            return leaseIsValid(attempt, clock.get())
                    && Boolean.FALSE.equals(storageStrategy.exists(attempt.getBucketName(), objectKey).block());
        } catch (RuntimeException exception) {
            log.warn(
                    "Media finalize attempt cleanup will retry: attemptId={}, cause={}",
                    attempt.getAttemptId(),
                    exception.getClass().getSimpleName());
            return false;
        }
    }

    private boolean leaseIsValid(MediaFinalizeAttempt attempt, LocalDateTime now) {
        return attempt.getCleanupLeaseUntil() != null && attempt.getCleanupLeaseUntil().isAfter(now);
    }
}
