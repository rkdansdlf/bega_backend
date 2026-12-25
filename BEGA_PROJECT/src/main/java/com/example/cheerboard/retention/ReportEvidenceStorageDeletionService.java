package com.example.cheerboard.retention;

import com.example.BegaDiary.Repository.SeatViewPhotoRepository;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.repository.PostImageRepository;
import com.example.cheerboard.storage.strategy.StorageObjectKey;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.common.validation.OwnerIdentity;
import com.example.media.entity.MediaAsset;
import com.example.media.entity.MediaAssetLink;
import com.example.media.entity.MediaDomain;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.Exceptions;
import reactor.core.scheduler.Schedulers;

/**
 * 신고 증거 미디어의 3단계 저장소 삭제(점유 → 저장소 호출 → 완료/실패 기록)와
 * 객체 참조 무결성 검사·미디어 자산 정리를 담당한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportEvidenceStorageDeletionService {

    private static final Duration STORAGE_CALL_TIMEOUT = Duration.ofSeconds(30);
    private static final String OWNER_GRACE = "GRACE";
    private static final String OWNER_FINALIZED = "FINALIZED";
    private static final String OWNER_RESTORED = "NOT_PENDING";
    private static final String SYSTEM_ACTOR = "SYSTEM";
    private static final int RETENTION_ID_SCAN_PAGE_SIZE = 100;

    private final ReportEvidenceMediaRetentionRepository retentionRepository;
    private final ReportEvidenceMediaRetentionEventRepository eventRepository;
    private final PostImageRepository postImageRepository;
    private final MediaAssetRepository mediaAssetRepository;
    private final MediaAssetLinkRepository mediaAssetLinkRepository;
    private final SeatViewPhotoRepository seatViewPhotos;
    private final UserRepository userRepository;
    private final StorageStrategy storageStrategy;
    private final StorageConfig storageConfig;
    private final PlatformTransactionManager transactionManager;

    int deleteDueObjectsFrom(
            LocalDateTime now,
            long startedNanos,
            boolean autoDeleteEnabled,
            int maxDeletesPerRun,
            LongSupplier monotonicNanos,
            EntityManager entityManager) {
        requireNoAmbientTransaction();
        if (!autoDeleteEnabled) {
            log.info("신고 증거 자동 삭제가 꺼져 있어 객체를 지우지 않습니다: pending={}",
                    retentionRepository.countByStatus(ReportEvidenceMediaStatus.DELETE_PENDING));
            return 0;
        }
        int limit = Math.max(0, maxDeletesPerRun);
        int claimed = 0;
        int deleted = 0;
        Long throughId = retentionRepository.findHighestId();
        if (throughId == null) return 0;
        if (limit == 0) {
            if (retentionRepository.countByStatus(ReportEvidenceMediaStatus.DELETE_PENDING) > 0) {
                log.warn("신고 증거 삭제 상한에 도달해 나머지는 다음 실행으로 넘깁니다: limit={}", limit);
            }
            return 0;
        }
        long afterId = 0L;
        while (afterId < throughId) {
            List<Long> ids = retentionRepository.findIdsByStatusAfterId(
                    ReportEvidenceMediaStatus.DELETE_PENDING, afterId, throughId,
                    PageRequest.of(0, RETENTION_ID_SCAN_PAGE_SIZE));
            if (ids.isEmpty()) break;
            for (Long id : ids) {
                afterId = id;
                try {
                    LocalDateTime claimTime = elapsedTime(now, startedNanos, monotonicNanos);
                    StorageDeletion job = transaction().execute(
                            status -> claimForDelete(id, claimTime, entityManager));
                    if (job == null) {
                        continue;
                    }
                    claimed++;
                    if (removeObject(job, now, startedNanos, monotonicNanos)) {
                        deleted++;
                    }
                } catch (RuntimeException ex) {
                    log.error("신고 증거 미디어 삭제 처리 실패: retentionId={}, error={}",
                            id, ex.getClass().getSimpleName());
                }
                if (claimed >= limit) {
                    if (hasMoreIds(ReportEvidenceMediaStatus.DELETE_PENDING, afterId, throughId)) {
                        log.warn("신고 증거 삭제 상한에 도달해 나머지는 다음 실행으로 넘깁니다: limit={}", limit);
                    }
                    return deleted;
                }
            }
            if (ids.size() < RETENTION_ID_SCAN_PAGE_SIZE) break;
        }
        return deleted;
    }

    private boolean hasMoreIds(ReportEvidenceMediaStatus status, long afterId, long throughId) {
        return afterId < throughId && !retentionRepository.findIdsByStatusAfterId(
                status, afterId, throughId, PageRequest.of(0, 1)).isEmpty();
    }

    /**
     * 운영자 삭제 승인이 아직 유효한지. 승인한 사건이 이 게시글의 유일한 미결 사건이고 이의제기가 없어야 한다.
     */
    private boolean releasedForCurrentCase(ReportEvidenceMediaRetention row) {
        if (row.getDeleteReason() != ReportEvidenceDeleteReason.OPERATOR_RELEASED || row.getReleaseCaseRef() == null) {
            return false;
        }
        Long appeals = retentionRepository.countOpenAppeals(row.getPostId());
        if (appeals != null && appeals > 0) {
            return false;
        }
        List<Long> open = retentionRepository.findOpenReportIds(row.getPostId());
        return open.size() == 1 && String.valueOf(open.get(0)).equals(row.getReleaseCaseRef());
    }

    /**
     * 1단계(짧은 트랜잭션, 행 잠금). 삭제 직전 조건을 다시 확인하고 통과하면 점유를 찍는다.
     * 점유하지 못하면 null을 돌려준다. 결정에 따라 상태를 바꾸는 경우도 여기서 함께 처리한다.
     */
    private StorageDeletion claimForDelete(Long retentionId, LocalDateTime now, EntityManager entityManager) {
        Long ownerId = retentionRepository.findOwnerId(retentionId)
                .orElseThrow(() -> new IllegalArgumentException("보관 기록을 찾을 수 없습니다: " + retentionId));
        // Account finalization and appeal handling lock the owner before the retention row.
        var lockedOwner = userRepository.findByIdForWrite(ownerId);
        ReportEvidenceMediaRetention row = findRowForUpdate(retentionId);
        entityManager.refresh(row, LockModeType.PESSIMISTIC_WRITE);
        if (!OwnerIdentity.isSameOwner(ownerId, row.getOwnerUserId())) {
            throw new IllegalStateException("Retention owner changed during claim");
        }
        if (row.getStatus() != ReportEvidenceMediaStatus.DELETE_PENDING || row.isDeleteClaimed(now)) {
            return null;
        }
        if (row.getNextAttemptAt() != null && now.isBefore(row.getNextAttemptAt())) {
            return null;
        }
        if (lockedOwner.isEmpty()) {
            row.markReviewRequired(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, null, SYSTEM_ACTOR, now);
            return null;
        }
        String owner = ownerState(row);
        if (OWNER_GRACE.equals(owner)) {
            // The owner can still recover, so nothing is deleted before finalization.
            if (row.hasDeletionStarted()) markUncertainDeletionForReview(row, now);
            return null;
        }
        if (OWNER_RESTORED.equals(owner)) {
            if (row.hasDeletionStarted()) {
                markUncertainDeletionForReview(row, now);
                return null;
            }
            row.markResolvedRestored(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.RESOLVED_RESTORED, null, SYSTEM_ACTOR, now);
            return null;
        }
        if (!OWNER_FINALIZED.equals(owner)) {
            row.markReviewRequired(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, null, SYSTEM_ACTOR, now);
            return null;
        }
        if (holdActive(row, now)) {
            if (row.hasDeletionStarted()) markUncertainDeletionForReview(row, now);
            else row.reactivate(now);
            return null;
        }
        if (retentionRepository.hasOpenCase(row.getPostId()) && !releasedForCurrentCase(row)
                && (!isPastRetention(row, now) || row.getUrgentReviewStartedAt() == null)) {
            // A case reopened (for example by an appeal) keeps the evidence. Past the window, a reopened case that has
            // not used its urgent review yet goes back through judgeActive, so it gets that one grace first.
            if (row.hasDeletionStarted()) markUncertainDeletionForReview(row, now);
            else row.reactivate(now);
            return null;
        }
        switch (referenceOf(row)) {
            case LIVE_REFERENCE -> {
                // A post image, media asset, or legacy hold still uses the object: an operator decides, as before.
                row.markReviewRequired(now);
                recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, null, SYSTEM_ACTOR, now);
                return null;
            }
            case RETENTION_ROW -> {
                // Another retention row still protects the object and will resolve itself. Defer, not a failure.
                row.deferDelete(now);
                return null;
            }
            default -> {
                // No other holder: the claim below is safe.
            }
        }
        row.claimForDelete(now);
        return new StorageDeletion(row.getId(), row.getPostImageId(), storageConfig.getCheerBucket(),
                row.getStoragePath(), row.getDeleteClaimToken());
    }

    private void markUncertainDeletionForReview(ReportEvidenceMediaRetention row, LocalDateTime now) {
        row.markReviewRequired(now);
        recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, null, SYSTEM_ACTOR, now);
        log.error("ALERT 삭제가 시작된 신고 증거에 보존 조건이 발생하여 검토가 필요합니다: retentionId={}", row.getId());
    }

    /**
     * 2단계(트랜잭션 밖). 저장소 호출만 한다. 호출은 호출 스레드 밖에서 돌리고 제한 시간을 건다.
     * 호출이 끝나서 실패하면 점유를 풀고 재시도를 예약한다. 제한 시간을 넘겼다면 호출이 아직 돌고 있을 수 있으므로
     * 점유를 유효 시간이 지날 때까지 둔다.
     */
    private boolean removeObject(
            StorageDeletion job, LocalDateTime baseTime, long startedNanos, LongSupplier monotonicNanos) {
        try {
            storageStrategy.deleteChecked(job.bucket(), job.storagePath())
                    .subscribeOn(Schedulers.boundedElastic())
                    .timeout(STORAGE_CALL_TIMEOUT)
                    .block();
        } catch (RuntimeException ex) {
            boolean timedOut = Exceptions.unwrap(ex) instanceof TimeoutException;
            LocalDateTime failureTime = elapsedTime(baseTime, startedNanos, monotonicNanos);
            transaction().executeWithoutResult(status -> recordDeleteFailure(job, ex, timedOut, failureTime));
            return false;
        }
        LocalDateTime completedAt = elapsedTime(baseTime, startedNanos, monotonicNanos);
        return Boolean.TRUE.equals(transaction().execute(status -> completeDelete(job, completedAt)));
    }

    private static LocalDateTime elapsedTime(
            LocalDateTime baseTime, long startedNanos, LongSupplier monotonicNanos) {
        long elapsed = monotonicNanos.getAsLong() - startedNanos;
        return baseTime.plusNanos(Math.max(0L, elapsed));
    }

    /** 3단계(짧은 트랜잭션, 행 잠금). 저장소 호출이 성공했으므로 게시글 이미지 행을 지우고 삭제를 기록한다. */
    private boolean completeDelete(StorageDeletion job, LocalDateTime now) {
        ReportEvidenceMediaRetention row = findRowForUpdate(job.retentionId());
        if (job.claimToken() == null || job.claimToken().isBlank() || row.getStatus() != ReportEvidenceMediaStatus.DELETE_PENDING
                || !Objects.equals(row.getDeleteClaimToken(), job.claimToken())) {
            return false;
        }
        if (referenceOf(row) != Reference.NONE) {
            // The storage call has already finished; preserve the path and a durable review record for recovery.
            log.error("ALERT 삭제한 객체를 다른 사용처가 가리키고 있습니다. 삭제 호출 중에 생긴 참조일 수 있습니다: retentionId={}",
                    row.getId());
            row.markReferenceDetectedAfterDelete(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, row.getDeleteReason(), SYSTEM_ACTOR, now);
            return false;
        }
        retirePostMediaAssets(row);
        postImageRepository.findById(job.postImageId()).ifPresent(postImageRepository::delete);
        row.markDeleted(now);
        recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.DELETED, row.getDeleteReason(), SYSTEM_ACTOR,
                now);
        return true;
    }

    /**
     * A managed asset linked only to this post was excluded from the reference guard so its evidence image could be
     * deleted. Retire that asset in the same transaction; otherwise its READY row and link would outlive the object.
     */
    private void retirePostMediaAssets(ReportEvidenceMediaRetention row) {
        Set<String> keys = StorageObjectKey.aliases(storageConfig.getCheerBucket(), row.getStoragePath());
        for (MediaAsset asset : mediaAssetRepository.findByObjectKeyIn(keys)) {
            MediaAssetLink link = mediaAssetLinkRepository.findById(asset.getId()).orElse(null);
            if (link == null || link.getDomain() != MediaDomain.CHEER
                    || !Objects.equals(link.getEntityId(), row.getPostId())) {
                continue;
            }
            mediaAssetLinkRepository.deleteByAssetId(asset.getId());
            asset.markDeleted();
        }
    }

    private void recordDeleteFailure(StorageDeletion job, RuntimeException ex, boolean timedOut, LocalDateTime now) {
        ReportEvidenceMediaRetention row = findRowForUpdate(job.retentionId());
        if (job.claimToken() == null || job.claimToken().isBlank() || row.getStatus() != ReportEvidenceMediaStatus.DELETE_PENDING
                || !Objects.equals(row.getDeleteClaimToken(), job.claimToken())) {
            return;
        }
        row.recordDeleteFailure(ex.getClass().getSimpleName(), now);
        if (!timedOut) {
            row.releaseDeleteClaim(now);
        }
        if (row.getAttemptCount() >= ReportEvidenceRetentionPolicy.ALERT_ATTEMPT_THRESHOLD) {
            log.error("ALERT 신고 증거 미디어 삭제가 반복 실패합니다: retentionId={}, postId={}, attempts={}, error={}",
                    row.getId(), row.getPostId(), row.getAttemptCount(), ex.getClass().getSimpleName());
        } else {
            log.warn("신고 증거 미디어 삭제 실패, 재시도 예약: retentionId={}, attempts={}, error={}",
                    row.getId(), row.getAttemptCount(), ex.getClass().getSimpleName());
        }
    }

    private static boolean holdActive(ReportEvidenceMediaRetention row, LocalDateTime now) {
        return row.getLegalBasis() != null
                && row.getLegalReviewDueAt() != null
                && now.isBefore(row.getLegalReviewDueAt());
    }

    private String ownerState(ReportEvidenceMediaRetention row) {
        List<String> states = retentionRepository.findOwnerDeletionState(row.getOwnerUserId());
        return states.isEmpty() ? "MISSING" : states.get(0);
    }

    private boolean isPastRetention(ReportEvidenceMediaRetention row, LocalDateTime now) {
        LocalDateTime until = ReportEvidenceRetentionPolicy.effectiveUntil(
                row.getRetainUntil(), row.getHardLimitAt(), row.getExtensionUntil());
        return !now.isBefore(until);
    }

    /** 객체를 아직 쓰는 주체가 있는지. 실제 사용처가 있으면 검토로, 다른 보존 기록만 있으면 기다린다. */
    private enum Reference { NONE, LIVE_REFERENCE, RETENTION_ROW }

    /**
     * 같은 저장소 객체를 다른 이미지, 이 게시글이 아닌 미디어 자산, 레거시 보류 기록, 좌석 사진이 가리키면 LIVE_REFERENCE,
     * 다른 보존 기록만 가리키면 RETENTION_ROW다. 객체 키는 저장소가 받아들이는 모든 표기로 확인한다.
     */
    private Reference referenceOf(ReportEvidenceMediaRetention row) {
        String bucket = storageConfig.getCheerBucket();
        String path = row.getStoragePath();
        // Other media writers do not yet serialize with evidence storage deletion.
        if (bucket == null || bucket.isBlank() || path == null || path.isBlank()
                || StorageObjectKey.isWithinResolvedPrefix(bucket, path, "diary/")
                || StorageObjectKey.isWithinResolvedPrefix(bucket, path, "media/diary/")
                || StorageObjectKey.isWithinResolvedPrefix(bucket, path, "profiles/")
                || StorageObjectKey.isWithinResolvedPrefix(bucket, path, "media/profile/")
                || StorageObjectKey.isWithinResolvedPrefix(bucket, path, "media/profile-feed/")
                || StorageObjectKey.isWithinResolvedPrefix(bucket, path, "chat/")
                || StorageObjectKey.isWithinResolvedPrefix(bucket, path, "media/chat/")
                || StorageObjectKey.isWithinResolvedPrefix(bucket, path, "media/seat-view/")) {
            return Reference.LIVE_REFERENCE;
        }
        Set<String> keys = StorageObjectKey.aliases(bucket, path);
        // The same check the media deletion paths use: exact spellings, plus a substring match on the shortest key.
        String shortest = keys.stream().min(Comparator.comparingInt(String::length)).orElseThrow();
        String substring = shortest.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        Long references = retentionRepository.countOtherReferences(keys, row.getPostImageId(), row.getPostId(), substring);
        boolean live = (references != null && references > 0)
                || seatViewPhotos.existsByTrimmedStoragePathIn(keys)
                || seatViewPhotos.existsPossiblyReferencingStoragePath(shortest);
        if (live) {
            return Reference.LIVE_REFERENCE;
        }
        Long protectingRows = retentionRepository.countProtectingRetentionRows(keys, row.getId(), substring);
        return protectingRows != null && protectingRows > 0 ? Reference.RETENTION_ROW : Reference.NONE;
    }

    private static void requireNoAmbientTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Evidence deletion must run outside an existing transaction");
        }
    }

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }

    private ReportEvidenceMediaRetention findRowForUpdate(Long retentionId) {
        return retentionRepository.findByIdForUpdate(retentionId)
                .orElseThrow(() -> new IllegalArgumentException("보관 기록을 찾을 수 없습니다: " + retentionId));
    }

    private void recordEvent(ReportEvidenceMediaRetention row, ReportEvidenceMediaRetentionEvent.EventType type,
                             ReportEvidenceDeleteReason reason, String actor, LocalDateTime now) {
        eventRepository.save(ReportEvidenceMediaRetentionEvent.builder()
                .retentionId(row.getId())
                .eventType(type)
                .reason(reason)
                .actor(actor)
                .createdAt(now)
                .build());
    }

    /** 1단계가 만든 삭제 작업. 저장소 호출과 결과 기록에 필요한 값만 담는다. */
    private record StorageDeletion(Long retentionId, Long postImageId, String bucket, String storagePath, String claimToken) {}
}
