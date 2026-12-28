package com.example.cheerboard.retention;

import com.example.BegaDiary.Repository.SeatViewPhotoRepository;
import com.example.admin.repository.AuditLogRepository;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.repository.PostImageRepository;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.media.repository.MediaAssetLinkRepository;
import com.example.media.repository.MediaAssetRepository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 신고된 게시글 이미지의 보관 기한을 관리한다. 계정 삭제 가드(purge 보류)와 독립적으로 동작하며,
 * 가드 쪽 상태를 읽거나 바꾸지 않는다.
 *
 * <p>자동 삭제는 설정으로 켜야 동작한다({@code report-evidence.media-retention.auto-delete-enabled}, 기본 꺼짐).
 * 꺼져 있으면 판정과 알림은 계속하지만 객체는 지우지 않는다. 한 번의 실행이 지우는 객체 수에도 상한이 있다.
 *
 * <p>객체 삭제는 세 단계다. 짧은 트랜잭션에서 행을 점유하고 검사한 뒤, DB 행 잠금 없이 저장소를 호출하고,
 * 다시 짧은 트랜잭션에서 결과를 기록한다. 저장소 호출이 느려도 DB 잠금이 길게 잡히지 않는다.
 *
 * <p>로그에는 저장소 경로, 사용자 식별자, 원본 예외 메시지를 남기지 않는다. 결정과 상태 변화는 이력 테이블에 남긴다.
 */
@Slf4j
@Service
public class ReportEvidenceMediaRetentionService {

    private static final String OWNER_GRACE = "GRACE";
    private static final String OWNER_FINALIZED = "FINALIZED";
    private static final String OWNER_RESTORED = "NOT_PENDING";
    private static final List<ReportEvidenceMediaStatus> CLOSED_STATUSES =
            List.of(ReportEvidenceMediaStatus.DELETED, ReportEvidenceMediaStatus.RESOLVED_RESTORED);
    private static final String SYSTEM_ACTOR = "SYSTEM";
    private static final int RETENTION_ID_SCAN_PAGE_SIZE = 100;

    private final ReportEvidenceMediaRetentionRepository retentionRepository;
    private final ReportEvidenceMediaRetentionEventRepository eventRepository;
    private final PlatformTransactionManager transactionManager;
    private final ReportEvidenceRetentionAdminService adminService;
    private final ReportEvidenceStorageDeletionService storageDeletionService;
    private java.util.function.LongSupplier monotonicNanos = System::nanoTime;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    /** 자동 삭제 스위치. 기본값은 꺼짐이며, 설정이 없으면 꺼진 상태로 남는다. 켜는 것은 배포 설정으로만 한다. */
    @Value("${report-evidence.media-retention.auto-delete-enabled:false}")
    private boolean autoDeleteEnabled = false;

    /** 한 번의 일일 작업이 저장소 삭제를 시도할 수 있는 객체 수의 상한. 0 이하면 삭제하지 않는다. */
    @Value("${report-evidence.media-retention.max-deletes-per-run:50}")
    private int maxDeletesPerRun = 50;

    public ReportEvidenceMediaRetentionService(
            ReportEvidenceMediaRetentionRepository retentionRepository,
            ReportEvidenceMediaRetentionEventRepository eventRepository,
            PostImageRepository postImageRepository,
            MediaAssetRepository mediaAssetRepository,
            MediaAssetLinkRepository mediaAssetLinkRepository,
            SeatViewPhotoRepository seatViewPhotos,
            AuditLogRepository auditLogRepository,
            UserRepository userRepository,
            StorageStrategy storageStrategy,
            StorageConfig storageConfig,
            PlatformTransactionManager transactionManager) {
        this(retentionRepository,
                eventRepository,
                postImageRepository,
                mediaAssetRepository,
                mediaAssetLinkRepository,
                seatViewPhotos,
                auditLogRepository,
                userRepository,
                storageStrategy,
                storageConfig,
                transactionManager,
                null,
                null);
    }

    @Autowired
    public ReportEvidenceMediaRetentionService(
            ReportEvidenceMediaRetentionRepository retentionRepository,
            ReportEvidenceMediaRetentionEventRepository eventRepository,
            PostImageRepository postImageRepository,
            MediaAssetRepository mediaAssetRepository,
            MediaAssetLinkRepository mediaAssetLinkRepository,
            SeatViewPhotoRepository seatViewPhotos,
            AuditLogRepository auditLogRepository,
            UserRepository userRepository,
            StorageStrategy storageStrategy,
            StorageConfig storageConfig,
            PlatformTransactionManager transactionManager,
            @Nullable ReportEvidenceRetentionAdminService adminService,
            @Nullable ReportEvidenceStorageDeletionService storageDeletionService) {
        this.retentionRepository = retentionRepository;
        this.eventRepository = eventRepository;
        this.transactionManager = transactionManager;
        this.adminService = adminService != null
                ? adminService
                : new ReportEvidenceRetentionAdminService(
                        retentionRepository, eventRepository, auditLogRepository);
        this.storageDeletionService = storageDeletionService != null
                ? storageDeletionService
                : new ReportEvidenceStorageDeletionService(
                        retentionRepository,
                        eventRepository,
                        postImageRepository,
                        mediaAssetRepository,
                        mediaAssetLinkRepository,
                        seatViewPhotos,
                        userRepository,
                        storageStrategy,
                        storageConfig,
                        transactionManager);
    }

    /** 매일 실행되는 전체 흐름. 단계마다 독립적으로 실행하므로 한 단계가 실패해도 나머지 단계는 계속 돈다. */
    public void runDaily(LocalDateTime now) {
        requireNoAmbientTransaction();
        long startedNanos = monotonicNanos.getAsLong();
        runPhase("discover", () -> discover(now));
        runPhase("expire", () -> expireDueRows(now));
        runPhase("urgent", () -> expireUrgentRows(now));
        runPhase("delete", () -> deleteDueObjectsFrom(now, startedNanos));
        runPhase("review-alert", () -> alertStaleReviewRows(elapsedTime(now, startedNanos)));
        runPhase("hold-alert", () -> alertLegalHoldsLapsingSoon(elapsedTime(now, startedNanos)));
    }

    /**
     * 검토 대상으로 등록된 뒤 기본 보관 기한이 지나도록 처리되지 않은 기록을 센다. 삭제나 판정은 하지 않고,
     * 운영자가 처리해야 한다는 신호로만 로그를 남긴다.
     */
    public long alertStaleReviewRows(LocalDateTime now) {
        long stale = retentionRepository.countByStatusAndUpdatedAtBefore(
                ReportEvidenceMediaStatus.REVIEW_REQUIRED, now.minus(ReportEvidenceRetentionPolicy.DEFAULT_RETENTION));
        if (stale > 0) {
            log.error("ALERT 검토 대기 신고 증거 미디어가 기본 보관 기한을 넘겼습니다: count={}", stale);
        }
        return stale;
    }

    /**
     * 법적 보존 검토 기한이 곧 끝나는 기록을 알린다. 기한이 끝나면 보존 근거가 사라지고 자동 삭제 대상이 되므로,
     * 운영자가 연장이나 재보존을 결정할 시간을 준다.
     */
    public long alertLegalHoldsLapsingSoon(LocalDateTime now) {
        long lapsing = retentionRepository.countLegalHoldsLapsingBetween(
                now, now.plus(ReportEvidenceRetentionPolicy.LEGAL_HOLD_ALERT_WINDOW), CLOSED_STATUSES);
        if (lapsing > 0) {
            log.error("ALERT 법적 보존 검토 기한이 14일 안에 끝나 자동 삭제 대상이 됩니다: count={}", lapsing);
        }
        return lapsing;
    }

    /**
     * 신고 이미지 중 보관 기록이 없는 것을 등록한다. 계정 삭제 요청이 대기 중인 소유자의 이미지만 등록한다.
     * 행은 게시글 이미지마다 하나다. 같은 저장소 객체를 여러 게시글이 가리켜도 각자의 기준일로 등록한다. 기준일과 주기
     * 시작일은 등록 시점에 행에 저장하고, 이후에는 바꾸지 않는다. 한 행의 데이터가 잘못되어도 나머지 행의 등록은 계속한다.
     */
    public int discover(LocalDateTime now) {
        Long throughId = retentionRepository.findHighestPostImageId();
        if (throughId == null) return 0;
        return discoverRowsThroughId(now, throughId, true) + discoverRowsThroughId(now, throughId, false);
    }

    private int discoverRowsThroughId(LocalDateTime now, long throughId, boolean withBase) {
        int created = 0;
        long afterId = 0L;
        while (afterId < throughId) {
            List<Object[]> rows = withBase
                    ? retentionRepository.findUnregisteredReportedImagesWithBaseAfterId(
                            afterId, throughId, PageRequest.of(0, RETENTION_ID_SCAN_PAGE_SIZE))
                    : retentionRepository.findUnregisteredReportedImagesWithoutBaseAfterId(
                            afterId, throughId, PageRequest.of(0, RETENTION_ID_SCAN_PAGE_SIZE));
            if (rows.isEmpty()) break;
            for (Object[] row : rows) {
                afterId = ((Number) row[0]).longValue();
                try {
                    boolean registered = withBase ? registerWithBase(row, now) : registerWithoutBase(row, now);
                    if (registered) created++;
                } catch (RuntimeException ex) {
                    if (withBase) {
                        log.error("신고 증거 미디어 보관 등록 행 처리 실패: error={}", ex.getClass().getSimpleName());
                    } else {
                        log.error("신고 증거 미디어 검토 등록 행 처리 실패: error={}", ex.getClass().getSimpleName());
                    }
                }
            }
            if (rows.size() < RETENTION_ID_SCAN_PAGE_SIZE) break;
        }
        return created;
    }

    /**
     * 활성 기록을 판정한다.
     * <ul>
     *   <li>소유자가 복구되었으면 보관 판단을 끝내고 RESOLVED_RESTORED로 닫는다. 기록은 감사를 위해 남긴다.</li>
     *   <li>법적 보존 근거가 있으면 검토 기한 전까지 유지한다. 기한이 지나면 보존 근거가 사라지고 일반 규칙을 따른다.</li>
     *   <li>사건이 종료되었으면 기한 전이라도 삭제 대기로 바꾼다.</li>
     *   <li>사건이 열려 있고 기본 보관 기한(연장 포함, 최대 90일)이 지났으면 자동 삭제하지 않고 긴급 검토로 보낸다.</li>
     * </ul>
     */
    public int expireDueRows(LocalDateTime now) {
        int changed = 0;
        Long throughId = retentionRepository.findHighestId();
        if (throughId == null) return 0;
        long afterId = 0L;
        while (afterId < throughId) {
            List<Long> ids = retentionRepository.findIdsByStatusAfterId(
                    ReportEvidenceMediaStatus.ACTIVE, afterId, throughId,
                    PageRequest.of(0, RETENTION_ID_SCAN_PAGE_SIZE));
            if (ids.isEmpty()) break;
            for (Long id : ids) {
                afterId = id;
                try {
                    if (Boolean.TRUE.equals(transaction().execute(status -> judgeActive(findRow(id), now)))) {
                        changed++;
                    }
                } catch (RuntimeException ex) {
                    log.error("신고 증거 미디어 만료 판정 실패: retentionId={}, error={}",
                            id, ex.getClass().getSimpleName());
                }
            }
            if (ids.size() < RETENTION_ID_SCAN_PAGE_SIZE) break;
        }
        return changed;
    }

    /**
     * 긴급 검토 중인 기록을 처리한다. 사건이 닫히거나 유예가 끝나도록 결정이 없으면 삭제 대기로 바꾼다.
     * 유예는 행마다 한 번만 주므로 이 단계는 보관을 무기한으로 늘리지 않는다.
     */
    public int expireUrgentRows(LocalDateTime now) {
        int changed = 0;
        Long throughId = retentionRepository.findHighestId();
        if (throughId == null) return 0;
        long afterId = 0L;
        while (afterId < throughId) {
            List<Long> ids = retentionRepository.findIdsByStatusAfterId(
                    ReportEvidenceMediaStatus.URGENT_REVIEW, afterId, throughId,
                    PageRequest.of(0, RETENTION_ID_SCAN_PAGE_SIZE));
            if (ids.isEmpty()) break;
            for (Long id : ids) {
                afterId = id;
                try {
                    if (Boolean.TRUE.equals(transaction().execute(status -> judgeUrgent(findRowForUpdate(id), now)))) {
                        changed++;
                    }
                } catch (RuntimeException ex) {
                    log.error("신고 증거 미디어 긴급 검토 판정 실패: retentionId={}, error={}",
                            id, ex.getClass().getSimpleName());
                }
            }
            if (ids.size() < RETENTION_ID_SCAN_PAGE_SIZE) break;
        }
        return changed;
    }

    /**
     * 삭제 대기 객체를 지운다. 자동 삭제가 꺼져 있으면 아무것도 지우지 않는다. 켜져 있으면 상한까지 한 객체씩
     * 점유, 저장소 호출, 결과 기록을 나눠서 처리한다. 저장소 호출 중에는 DB 행 잠금을 잡지 않는다.
     */
    public int deleteDueObjects(LocalDateTime now) {
        requireNoAmbientTransaction();
        return deleteDueObjectsFrom(now, monotonicNanos.getAsLong());
    }

    private int deleteDueObjectsFrom(LocalDateTime now, long startedNanos) {
        return storageDeletionService.deleteDueObjectsFrom(
                now, startedNanos, autoDeleteEnabled, maxDeletesPerRun, monotonicNanos, entityManager);
    }

    /** 서버 시각으로 연장을 승인한다. 승인자는 현재 로그인한 관리자다. */
    @Transactional
    public void approveExtension(Long retentionId, LocalDateTime until, String caseRef) {
        approveExtensionAt(retentionId, until, caseRef, LocalDateTime.now());
    }

    void approveExtensionAt(Long retentionId, LocalDateTime until, String caseRef, LocalDateTime now) {
        adminService.approveExtensionAt(retentionId, until, caseRef, now);
    }

    /** 서버 시각으로 법적 보존 근거를 기록한다. 승인자는 현재 로그인한 관리자다. */
    @Transactional
    public void placeLegalHold(Long retentionId, String basis, LocalDateTime reviewDueAt) {
        placeLegalHoldAt(retentionId, basis, reviewDueAt, LocalDateTime.now());
    }

    void placeLegalHoldAt(Long retentionId, String basis, LocalDateTime reviewDueAt, LocalDateTime now) {
        adminService.placeLegalHoldAt(retentionId, basis, reviewDueAt, now);
    }

    /** 서버 시각으로 검토 대기 기록의 삭제를 승인한다. 승인자는 현재 로그인한 관리자다. */
    @Transactional
    public void releaseForDeletion(Long retentionId, String caseRef, String note) {
        releaseForDeletionAt(retentionId, caseRef, note, LocalDateTime.now());
    }

    void releaseForDeletionAt(Long retentionId, String caseRef, String note, LocalDateTime now) {
        adminService.releaseForDeletionAt(retentionId, caseRef, note, now);
    }

    private boolean registerWithBase(Object[] row, LocalDateTime now) {
        String path = String.valueOf(row[3]);
        LocalDateTime firstRequestedAt = ReportEvidenceRetentionPolicy.toLocalDateTime(row[4]);
        LocalDateTime cycleStartedAt = ReportEvidenceRetentionPolicy.toLocalDateTime(row[5]);
        LocalDateTime earliestReportAt = ReportEvidenceRetentionPolicy.toLocalDateTime(row[6]);
        LocalDateTime base = ReportEvidenceRetentionPolicy.evidenceBase(
                firstRequestedAt, cycleStartedAt, earliestReportAt);
        return register(() -> ReportEvidenceMediaRetention.activeWithBase(
                toLong(row[0]), toLong(row[1]), toLong(row[2]), path, base, cycleStartedAt, now), now);
    }

    private boolean registerWithoutBase(Object[] row, LocalDateTime now) {
        String path = String.valueOf(row[3]);
        return register(() -> ReportEvidenceMediaRetention.reviewRequired(
                toLong(row[0]), toLong(row[1]), toLong(row[2]), path, now), now);
    }

    private boolean judgeActive(ReportEvidenceMediaRetention row, LocalDateTime now) {
        if (row.getStatus() != ReportEvidenceMediaStatus.ACTIVE) return false;
        if (row.hasDeletionStarted()) {
            markUncertainDeletionForReview(row, now);
            return true;
        }
        String owner = ownerState(row);
        if (OWNER_GRACE.equals(owner)) {
            return false;
        }
        if (OWNER_RESTORED.equals(owner)) {
            row.markResolvedRestored(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.RESOLVED_RESTORED, null, SYSTEM_ACTOR, now);
            return true;
        }
        if (!OWNER_FINALIZED.equals(owner)) {
            row.markReviewRequired(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, null, SYSTEM_ACTOR, now);
            return true;
        }
        if (holdActive(row, now)) {
            return false;
        }
        if (row.getRetainUntil() == null || row.getHardLimitAt() == null) {
            // Undated legacy evidence has no safe automatic expiry date, even after a legal hold lapses or its case closes.
            row.markReviewRequired(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, null, SYSTEM_ACTOR, now);
            return true;
        }
        // A lapsed hold no longer protects the evidence: the normal rules decide, so a closed case is deleted.
        if (!retentionRepository.hasOpenCase(row.getPostId())) {
            markDeletePending(row, closedReason(row), now);
            return true;
        }
        LocalDateTime until = ReportEvidenceRetentionPolicy.effectiveUntil(
                row.getRetainUntil(), row.getHardLimitAt(), row.getExtensionUntil());
        if (now.isBefore(until)) {
            return false;
        }
        // The case is still open past its window. Never delete it on the spot: give one review grace, then decide.
        if (row.getHardLimitAt() != null
                && !ReportEvidenceRetentionPolicy.graceFitsBeforeCap(now, row.getHardLimitAt())) {
            // Less than the minimum grace is left before the cap. Deleting now would break the grace, so an operator decides.
            row.markReviewRequired(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED,
                    ReportEvidenceDeleteReason.OVER_CAP_NO_GRACE, SYSTEM_ACTOR, now);
            log.error("ALERT 열린 사건의 신고 증거가 상한 여유 기간 안에 들어와 운영자 검토로 보냅니다: retentionId={}, postId={}",
                    row.getId(), row.getPostId());
            return true;
        }
        if (row.markUrgentReview(now)) {
            log.error("ALERT 열린 사건의 신고 증거가 기본 보관 기한을 넘겨 긴급 검토 대상이 되었습니다: retentionId={}, postId={}",
                    row.getId(), row.getPostId());
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.URGENT_REVIEW_STARTED, null, SYSTEM_ACTOR, now);
            return true;
        }
        markDeletePending(row, ReportEvidenceDeleteReason.URGENT_GRACE_EXPIRED, now);
        return true;
    }

    private boolean judgeUrgent(ReportEvidenceMediaRetention row, LocalDateTime now) {
        if (row.getStatus() != ReportEvidenceMediaStatus.URGENT_REVIEW) return false;
        if (row.hasDeletionStarted()) {
            markUncertainDeletionForReview(row, now);
            return true;
        }
        // A review lasts at least one run: a row classified in this run is decided by a later run, never by the same one.
        if (row.getUrgentReviewStartedAt() != null && !now.isAfter(row.getUrgentReviewStartedAt())) {
            return false;
        }
        String owner = ownerState(row);
        if (OWNER_GRACE.equals(owner)) {
            return false;
        }
        if (OWNER_RESTORED.equals(owner)) {
            row.markResolvedRestored(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.RESOLVED_RESTORED, null, SYSTEM_ACTOR, now);
            return true;
        }
        if (!OWNER_FINALIZED.equals(owner)) {
            row.markReviewRequired(now);
            recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, null, SYSTEM_ACTOR, now);
            return true;
        }
        if (!retentionRepository.hasOpenCase(row.getPostId())) {
            markDeletePending(row, closedReason(row), now);
            return true;
        }
        // A missing due time counts as due: the grace must never leave a row stuck.
        if (row.getUrgentReviewDueAt() != null && now.isBefore(row.getUrgentReviewDueAt())) {
            return false;
        }
        // The grace ended with no decision. The row is never held indefinitely without an approved basis.
        log.error("ALERT 긴급 검토 유예가 결정 없이 끝나 삭제 대상으로 전환합니다: retentionId={}, postId={}",
                row.getId(), row.getPostId());
        markDeletePending(row, ReportEvidenceDeleteReason.URGENT_GRACE_EXPIRED, now);
        return true;
    }

    private void markUncertainDeletionForReview(ReportEvidenceMediaRetention row, LocalDateTime now) {
        row.markReviewRequired(now);
        recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED, null, SYSTEM_ACTOR, now);
        log.error("ALERT 삭제가 시작된 신고 증거에 보존 조건이 발생하여 검토가 필요합니다: retentionId={}", row.getId());
    }

    private LocalDateTime elapsedTime(LocalDateTime baseTime, long startedNanos) {
        long elapsed = monotonicNanos.getAsLong() - startedNanos;
        return baseTime.plusNanos(Math.max(0L, elapsed));
    }

    /** A legal hold keeps the evidence until its review date. After that date the hold lapses (see the lapse rules). */
    private static boolean holdActive(ReportEvidenceMediaRetention row, LocalDateTime now) {
        return row.getLegalBasis() != null
                && row.getLegalReviewDueAt() != null
                && now.isBefore(row.getLegalReviewDueAt());
    }

    /** 보존 근거가 법적 보존 하나뿐이고 그 기한이 지났으면 보존 해제, 아니면 사건 종결로 본다. */
    private static ReportEvidenceDeleteReason closedReason(ReportEvidenceMediaRetention row) {
        return row.getLegalBasis() != null ? ReportEvidenceDeleteReason.HOLD_LAPSED : ReportEvidenceDeleteReason.CASE_CLOSED;
    }

    private void markDeletePending(ReportEvidenceMediaRetention row, ReportEvidenceDeleteReason reason,
                                   LocalDateTime now) {
        row.markDeletePending(reason, now);
        recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.DELETE_PENDING, reason, SYSTEM_ACTOR, now);
    }

    /**
     * 소유자 계정 상태. GRACE는 복구 가능한 유예 기간, FINALIZED는 최종 처리 완료, NOT_PENDING은 복구된 상태,
     * MISSING은 계정이 없는 상태다.
     */
    private String ownerState(ReportEvidenceMediaRetention row) {
        List<String> states = retentionRepository.findOwnerDeletionState(row.getOwnerUserId());
        return states.isEmpty() ? "MISSING" : states.get(0);
    }

    private boolean register(Supplier<ReportEvidenceMediaRetention> factory, LocalDateTime now) {
        try {
            ReportEvidenceMediaRetention entity = factory.get();
            transaction().executeWithoutResult(status -> {
                ReportEvidenceMediaRetention saved = retentionRepository.save(entity);
                ReportEvidenceMediaRetentionEvent.EventType type = saved.getStatus() == ReportEvidenceMediaStatus.REVIEW_REQUIRED
                        ? ReportEvidenceMediaRetentionEvent.EventType.REVIEW_REQUIRED
                        : ReportEvidenceMediaRetentionEvent.EventType.REGISTERED;
                recordEvent(saved, type, null, SYSTEM_ACTOR, now);
            });
            return true;
        } catch (RuntimeException ex) {
            log.error("신고 증거 미디어 보관 등록 실패: error={}", ex.getClass().getSimpleName());
            return false;
        }
    }

    private void runPhase(String phase, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException ex) {
            log.error("신고 증거 미디어 보관 단계 실패: phase={}, error={}", phase, ex.getClass().getSimpleName());
        }
    }

    private static void requireNoAmbientTransaction() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Evidence deletion must run outside an existing transaction");
        }
    }

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }

    /** 짧은 트랜잭션 안에서 행을 잠근다. 외부 저장소 호출은 이 잠금 밖에서 한다. */
    private ReportEvidenceMediaRetention findRowForUpdate(Long retentionId) {
        return retentionRepository.findByIdForUpdate(retentionId)
                .orElseThrow(() -> new IllegalArgumentException("보관 기록을 찾을 수 없습니다: " + retentionId));
    }

    private ReportEvidenceMediaRetention findRow(Long retentionId) {
        return retentionRepository.findById(retentionId)
                .orElseThrow(() -> new IllegalArgumentException("보관 기록을 찾을 수 없습니다: " + retentionId));
    }

    /** 이력 한 줄을 추가한다. 시스템 전이는 reason을 넣는다. */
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

    private static Long toLong(Object value) {
        return ((Number) value).longValue();
    }
}
