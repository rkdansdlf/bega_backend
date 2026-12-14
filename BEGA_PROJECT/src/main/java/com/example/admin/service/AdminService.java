package com.example.admin.service;

import com.example.admin.dto.AdminMateDto;
import com.example.admin.dto.AdminNonCanonicalCleanupTrackerDto;
import com.example.admin.dto.AdminNonCanonicalCleanupTrackerUpsertRequest;
import com.example.admin.dto.AdminPostDto;
import com.example.admin.dto.AdminReportActionReq;
import com.example.admin.dto.AdminReportAppealDecisionReq;
import com.example.admin.dto.AdminReportAppealReq;
import com.example.admin.dto.AdminReportDto;
import com.example.admin.dto.AdminStatsDto;
import com.example.admin.dto.AdminUserDto;
import com.example.admin.entity.AdminNonCanonicalCleanupTrackerEntity;
import com.example.admin.entity.AuditLog;
import com.example.admin.repository.AdminNonCanonicalCleanupTrackerRepository;
import com.example.admin.repository.AuditLogRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.CheerPostReport;
import com.example.cheerboard.domain.ReportReason;
import com.example.cheerboard.repo.AdminReportListProjection;
import com.example.cheerboard.repo.CheerPostAuthorCountProjection;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.repo.CheerReportRepo;
import com.example.cheerboard.service.CheerPostService;
import com.example.auth.service.AccountDeletionFinalizationService;
import com.example.auth.service.AccountDeletionContentService;
import com.example.auth.service.AccountDeletionIdentityService;
import com.example.common.exception.ConflictBusinessException;
import com.example.mate.entity.Party;
import com.example.mate.repository.PartyRepository;
import com.example.media.repository.MediaAssetRepository;
import com.example.prediction.GameScoreSyncBatchResultDto;
import com.example.prediction.GameInningScoreRequestDto;
import com.example.prediction.GameScoreSyncResultDto;
import com.example.prediction.GameStatusMismatchBatchResultDto;
import com.example.prediction.GameStatusRepairBatchResultDto;
import com.example.prediction.PredictionService;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.Hibernate;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 관리자 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdminService {

    private final UserRepository userRepository;
    private final CheerPostRepo cheerPostRepository;
    private final CheerReportRepo cheerReportRepo;
    private final MediaAssetRepository mediaAssetRepository;
    private final com.example.cheerboard.retention.ReportEvidenceMediaRetentionRepository evidenceRetentionRepository;
    private final PartyRepository partyRepository;
    private final CacheManager cacheManager;
    private final AuditLogRepository auditLogRepository;
    private final AdminNonCanonicalCleanupTrackerRepository nonCanonicalCleanupTrackerRepository;
    private final PredictionService predictionService;
    private final CheerPostService cheerPostService;
    private final AdminUserDeletionPreparationService deletionPreparationService;
    private final AccountDeletionFinalizationService deletionFinalizationService;
    private final AccountDeletionContentService accountDeletionContentService;
    private final AdminMateDeletionGuard mateDeletionGuard;
    private static final Set<String> NON_CANONICAL_TRACKER_STATUSES =
            Set.of("draft", "requested", "in_progress", "done");
    private static final int POST_COUNT_AUTHOR_BATCH_SIZE = 900;

    /**
     * 대시보드 통계 조회
     */
    public AdminStatsDto getStats() {
        long totalUsers = userRepository.count();
        long totalPosts = cheerPostRepository.count();
        long totalMates = partyRepository.count();

        return Objects.requireNonNull(AdminStatsDto.builder()
                .totalUsers(totalUsers)
                .totalPosts(totalPosts)
                .totalMates(totalMates)
                .build());
    }

    /**
     * 유저 목록 조회 (검색 기능 포함) - ID 순
     */
    public List<AdminUserDto> getUsers(String search) {
        List<UserEntity> users;

        if (search != null && !search.trim().isEmpty()) {
            // 이메일 또는 이름으로 검색
            users = userRepository.findByEmailContainingOrNameContainingOrderByIdAsc(
                    search.trim(),
                    search.trim());
        } else {
            // 🔥 전체 조회 (ID 순)
            users = userRepository.findAllByOrderByIdAsc();
        }

        if (users.isEmpty()) {
            return new ArrayList<>();
        }

        List<Long> userIds = users.stream()
                .map(user -> Objects.requireNonNull(user.getId(), "User ID must not be null"))
                .collect(Collectors.toList());
        Map<Long, Long> postCounts = new HashMap<>();
        for (int start = 0; start < userIds.size(); start += POST_COUNT_AUTHOR_BATCH_SIZE) {
            int end = Math.min(start + POST_COUNT_AUTHOR_BATCH_SIZE, userIds.size());
            List<CheerPostAuthorCountProjection> counts = cheerPostRepository.findPostCountsByAuthorIds(
                    userIds.subList(start, end));
            counts.forEach(count -> postCounts.put(count.getAuthorId(), count.getPostCount()));
        }

        return Objects.requireNonNull(users.stream()
                .map(user -> convertToAdminUserDto(user, postCounts.getOrDefault(user.getId(), 0L)))
                .collect(Collectors.toList()));
    }

    /**
     * 게시글 목록 조회 (최신순)
     */
    public List<AdminPostDto> getPosts() {
        // 🔥 createdAt 기준 내림차순 정렬
        List<CheerPost> posts = cheerPostRepository.findAllByOrderByCreatedAtDesc();

        return Objects.requireNonNull(posts.stream()
                .map(this::convertToAdminPostDto)
                .collect(Collectors.toList()));
    }

    /**
     * CheerPost → AdminPostDto 변환
     */
    private AdminPostDto convertToAdminPostDto(CheerPost post) {
        // 🔥 HOT 판단 로직: 좋아요 10개 이상 또는 조회수 100 이상
        boolean isHot = post.getLikeCount() >= 10 || post.getViews() >= 100;

        return Objects.requireNonNull(AdminPostDto.builder()
                .id(post.getId())
                .team(post.getTeamId())
                .content(post.getContent())
                .author(post.getAuthor().getName())
                .createdAt(post.getCreatedAt())
                .likeCount(post.getLikeCount())
                .commentCount(post.getCommentCount())
                .views(post.getViews())
                .isHot(isHot)
                .build());
    }

    /**
     * 메이트 목록 조회 (최신순)
     */
    public List<AdminMateDto> getMates() {
        List<Party> parties = partyRepository.findAllByOrderByCreatedAtDesc();

        return Objects.requireNonNull(parties.stream()
                .map(this::convertToAdminMateDto)
                .collect(Collectors.toList()));
    }

    /**
     * Party → AdminMateDto 변환
     */
    private AdminMateDto convertToAdminMateDto(Party party) {
        return Objects.requireNonNull(AdminMateDto.builder()
                .id(party.getId())
                .teamId(party.getTeamId())
                .title(party.getDescription().length() > 30
                        ? party.getDescription().substring(0, 30) + "..."
                        : party.getDescription()) // 설명을 제목처럼 사용
                .stadium(party.getStadium())
                .gameDate(party.getGameDate())
                .currentMembers(party.getCurrentParticipants())
                .maxMembers(party.getMaxParticipants())
                .status(party.getStatus().name().toLowerCase()) // PENDING → pending
                .createdAt(party.getCreatedAt())
                .hostName(party.getHostName())
                .homeTeam(party.getHomeTeam())
                .awayTeam(party.getAwayTeam())
                .section(party.getSection())
                .build());
    }

    /**
     * 사용자 삭제를 비활성화 + due marker 기록 후 공통 finalizer에 위임한다.
     * finalizer는 별도 트랜잭션이므로 실패해도 scheduler가 due marker를 재시도할 수 있다.
     * 게시물 purge 대기로 보류되면 DEFERRED를 돌려주어 호출자가 완료가 아님을 알 수 있게 한다.
     */
    public AccountDeletionFinalizationService.Outcome deleteUser(Long userId, Long adminId) {
        Long requiredUserId = Objects.requireNonNull(userId, "userId must not be null");
        deletionPreparationService.disableForDeletion(requiredUserId, adminId);
        return deletionFinalizationService.finalizeImmediatelyAfterAdminDeletion(requiredUserId, adminId);
    }

    /**
     * 응원 게시글 삭제
     * 
     * @param postId  삭제할 게시글 ID
     * @param adminId 삭제를 수행하는 관리자 ID (감사 로그용, nullable)
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void deletePost(Long postId, Long adminId) {
        Long id = Objects.requireNonNull(postId, "postId must not be null");
        Consumer<CheerPost> auditAction = post -> {
            if (adminId == null) {
                return;
            }
            AuditLog auditLog = AuditLog.builder()
                    .adminId(adminId)
                    .targetUserId(post.getAuthor().getId())
                    .action(AuditLog.AuditAction.DELETE_POST)
                    .oldValue(post.getContent())
                    .newValue(null)
                    .description("게시글 삭제 (ID: " + id + ")")
                    .build();
            auditLogRepository.save(Objects.requireNonNull(auditLog));
        };
        cheerPostService.deletePostByAdmin(id, auditAction);
        if (adminId != null) {
            log.info("Post {} soft-deleted by admin {}.", id, adminId);
        }
    }

    /**
     * 메이트 모임 삭제
     * 
     * @param mateId  삭제할 메이트 모임 ID
     * @param adminId 삭제를 수행하는 관리자 ID (감사 로그용, nullable)
     */
    @Transactional
    public void deleteMate(Long mateId, Long adminId) {
        Long id = Objects.requireNonNull(mateId, "mateId must not be null");

        Party party = partyRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new IllegalArgumentException("메이트 모임을 찾을 수 없습니다."));

        mateDeletionGuard.ensureNoLinkedRecords(id);

        String partyDesc = party.getDescription();
        Long hostId = party.getHostId();

        partyRepository.delete(party);

        // 감사 로그 기록
        if (adminId != null) {
            AuditLog auditLog = AuditLog.builder()
                    .adminId(adminId)
                    .targetUserId(hostId)
                    .action(AuditLog.AuditAction.DELETE_MATE)
                    .oldValue(partyDesc)
                    .newValue(null)
                    .description("메이트 모임 삭제 (ID: " + mateId + ")")
                    .build();
            auditLogRepository.save(Objects.requireNonNull(auditLog));
            log.info("Mate {} deleted by admin {}. Description: {}", mateId, adminId, partyDesc);
        }
    }

    private static final LocalDateTime REPORT_FILTER_MIN_AT = LocalDateTime.of(1970, 1, 1, 0, 0);
    private static final LocalDateTime REPORT_FILTER_MAX_AT = LocalDateTime.of(9999, 12, 31, 23, 59, 59);

    @Transactional(readOnly = true)
    public Page<AdminReportDto> getReports(
            String status,
            String reason,
            LocalDate fromDate,
            LocalDate toDate,
            int page,
            int size) {
        CheerPostReport.ReportStatus statusFilter = parseReportStatus(status);
        ReportReason reasonFilter = parseReportReason(reason);
        // The repository query takes non-null bounds (null timestamp parameters break on PostgreSQL).
        LocalDateTime fromAt = fromDate != null ? fromDate.atStartOfDay() : REPORT_FILTER_MIN_AT;
        LocalDateTime toAt = toDate != null ? toDate.plusDays(1).atStartOfDay().minusNanos(1) : REPORT_FILTER_MAX_AT;
        Pageable pageable = PageRequest.of(Math.max(page, 0), Math.max(size, 1));

        return cheerReportRepo.findForAdmin(statusFilter, reasonFilter, fromAt, toAt, pageable)
                .map(this::convertToAdminReportListDto);
    }

    @Transactional(readOnly = true)
    public AdminReportDto getReport(Long reportId) {
        AdminReportListProjection report = cheerReportRepo.findAdminReportById(reportId)
                .orElseThrow(() -> new IllegalArgumentException("신고 케이스를 찾을 수 없습니다."));
        return convertToAdminReportListDto(report);
    }

    @Transactional
    public AdminReportDto handleReport(Long reportId, AdminReportActionReq req, Long adminId) {
        if (req == null || req.action() == null) {
            throw new IllegalArgumentException("조치(action)는 필수입니다.");
        }

        LockedReport locked = lockReportOwnerThenReport(reportId);
        CheerPostReport report = locked.report();

        report.setStatus(CheerPostReport.ReportStatus.RESOLVED);
        report.setAdminAction(req.action());
        report.setAdminMemo(req.adminMemo());
        report.setHandledBy(adminId);
        report.setHandledAt(LocalDateTime.now());

        if (req.action() == CheerPostReport.AdminAction.TAKE_DOWN) {
            locked.post().setDeleted(true);
            cheerPostRepository.save(locked.post());
        } else if (req.action() == CheerPostReport.AdminAction.RESTORE) {
            if (locked.post().getPurgeStartedAt() != null) {
                throw new ConflictBusinessException("POST_PURGE_STARTED", "이미 영구 삭제가 시작된 게시글은 복구할 수 없습니다.");
            }
            com.example.cheerboard.service.CheerPurgeCoordination.assertNoStartedPurge(cheerPostRepository, locked.owner().getId());
            com.example.cheerboard.service.CheerPurgeCoordination.assertNoOwnedReservedAssets(mediaAssetRepository, locked.owner().getId());
            locked.post().setDeleted(false);
            cheerPostRepository.save(locked.post());
        }

        CheerPostReport saved = cheerReportRepo.save(Objects.requireNonNull(report));

        if (adminId != null) {
            AuditLog.AuditAction auditAction = toAuditAction(req.action());
            if (auditAction != null) {
                AuditLog auditLog = AuditLog.builder()
                        .adminId(adminId)
                        .targetUserId(locked.owner().getId())
                        .action(auditAction)
                        .oldValue(saved.getReason().name())
                        .newValue(saved.getStatus().name())
                        .description("신고 케이스 처리 (ID: " + saved.getId() + ", action: " + req.action().name() + ")")
                        .build();
                auditLogRepository.save(Objects.requireNonNull(auditLog));
            }
        }

        // Media reservation may clear the persistence context before the response is built.
        Hibernate.initialize(saved.getReporter());
        anonymizeDeletedOwnerIfCasesAreClosed(locked.owner());

        return Objects.requireNonNull(convertToAdminReportDto(saved));
    }

    @Transactional
    public AdminReportDto requestAppeal(Long reportId, AdminReportAppealReq req, Long userId) {
        LockedReport locked = lockReportOwnerThenReport(reportId);
        com.example.cheerboard.service.CheerPurgeCoordination.assertNoStartedPurge(cheerPostRepository, locked.owner().getId());
        com.example.cheerboard.service.CheerPurgeCoordination.assertNoOwnedReservedAssets(mediaAssetRepository, locked.owner().getId());
        if (evidenceRetentionRepository.existsUnresolvedDeletionStartedByOwner(locked.owner().getId())) {
            throw new ConflictBusinessException("EVIDENCE_DELETION_STARTED", "신고 증거 삭제가 시작되어 이의제기를 접수할 수 없습니다. 관리자 검토가 필요합니다.");
        }
        CheerPostReport report = locked.report();

        report.setAppealStatus(CheerPostReport.AppealStatus.REQUESTED);
        report.setAppealReason(req != null ? req.appealReason() : null);
        report.setAppealCount((report.getAppealCount() == null ? 0 : report.getAppealCount()) + 1);

        CheerPostReport saved = cheerReportRepo.save(Objects.requireNonNull(report));

        if (userId != null) {
            AuditLog auditLog = AuditLog.builder()
                    .adminId(userId)
                    .targetUserId(locked.owner().getId())
                    .action(AuditLog.AuditAction.WARN_REPEATED_INFRACTION)
                    .oldValue(saved.getStatus().name())
                    .newValue(saved.getAppealStatus().name())
                    .description("신고 케이스 이의제기 등록 (ID: " + saved.getId() + ")")
                    .build();
            auditLogRepository.save(Objects.requireNonNull(auditLog));
        }

        return Objects.requireNonNull(convertToAdminReportDto(saved));
    }

    @Transactional
    public AdminReportDto decideReportAppeal(
            Long reportId,
            AdminReportAppealDecisionReq req,
            Long adminId) {
        if (req == null || req.decision() == null) {
            throw new IllegalArgumentException("이의제기 결정은 필수입니다.");
        }

        LockedReport locked = lockReportOwnerThenReport(reportId);
        CheerPostReport report = locked.report();
        CheerPostReport.AppealStatus current = report.getAppealStatus() == null
                ? CheerPostReport.AppealStatus.NONE
                : report.getAppealStatus();
        CheerPostReport.AppealStatus target = CheerPostReport.AppealStatus.valueOf(req.decision().name());

        if (current == CheerPostReport.AppealStatus.NONE) {
            throw new ConflictBusinessException("APPEAL_NOT_REQUESTED", "접수된 이의제기가 없습니다.");
        }
        if (current != target
                && (current == CheerPostReport.AppealStatus.ACCEPTED
                    || current == CheerPostReport.AppealStatus.REJECTED)) {
            throw new ConflictBusinessException("APPEAL_ALREADY_DECIDED", "이미 종결된 이의제기 결정은 변경할 수 없습니다.");
        }

        CheerPostReport saved = report;
        if (current != target) {
            report.setAppealStatus(target);
            saved = cheerReportRepo.save(Objects.requireNonNull(report));
            if (adminId != null) {
                AuditLog auditLog = AuditLog.builder()
                        .adminId(adminId)
                        .targetUserId(locked.owner().getId())
                        .action(AuditLog.AuditAction.DECIDE_REPORT_APPEAL)
                        .oldValue(current.name())
                        .newValue(target.name())
                        .description("신고 이의제기 결정 (ID: " + saved.getId() + ")")
                        .build();
                auditLogRepository.save(Objects.requireNonNull(auditLog));
            }
        }

        if (target == CheerPostReport.AppealStatus.ACCEPTED
                || target == CheerPostReport.AppealStatus.REJECTED) {
            Hibernate.initialize(saved.getReporter());
            anonymizeDeletedOwnerIfCasesAreClosed(locked.owner());
        }

        return Objects.requireNonNull(convertToAdminReportDto(saved));
    }

    private LockedReport lockReportOwnerThenReport(Long reportId) {
        Long ownerId = cheerReportRepo.findPostAuthorIdByReportId(reportId)
                .orElseThrow(() -> new IllegalArgumentException("신고 케이스를 찾을 수 없습니다."));
        if (ownerId == null) {
            throw new ConflictBusinessException("REPORT_OWNER_MISSING", "신고 게시물 작성자를 확인할 수 없습니다.");
        }
        UserEntity owner = userRepository.findByIdForWrite(ownerId)
                .orElseThrow(() -> new ConflictBusinessException(
                        "REPORT_OWNER_MISSING", "신고 게시물 작성자 계정을 확인할 수 없습니다."));
        Long postId = cheerReportRepo.findPostIdByReportId(reportId)
                .orElseThrow(() -> new IllegalArgumentException("신고 게시물을 찾을 수 없습니다."));
        CheerPost post = cheerPostRepository.findIncludingDeletedByIdForUpdate(postId)
                .orElseThrow(() -> new IllegalArgumentException("신고 게시물을 찾을 수 없습니다."));
        CheerPostReport report = cheerReportRepo.findByIdForWrite(reportId)
                .orElseThrow(() -> new IllegalArgumentException("신고 케이스를 찾을 수 없습니다."));
        if (report.getPost() == null || !Objects.equals(postId, report.getPost().getId())
                || post.getAuthor() == null || !Objects.equals(ownerId, post.getAuthor().getId())) {
            throw new ConflictBusinessException(
                    "REPORT_OWNER_CHANGED", "신고 게시물 작성자가 변경되어 다시 확인해야 합니다.");
        }
        report.setPost(post);
        return new LockedReport(report, owner, post);
    }

    private void anonymizeDeletedOwnerIfCasesAreClosed(UserEntity owner) {
        if (!AccountDeletionIdentityService.isAnonymizedTombstone(owner)) {
            return;
        }
        cheerReportRepo.flush();
        Set<Long> openPostIds = cheerReportRepo.findOpenModerationPostIdsByAuthorId(owner.getId());
        if (openPostIds != null && openPostIds.isEmpty()) {
            var result = accountDeletionContentService.anonymize(owner.getId());
            UserEntity currentOwner = userRepository.findByIdForWrite(owner.getId())
                    .orElseThrow(() -> new IllegalStateException("The account disappeared during content finalization"));
            currentOwner.setContentAnonymizationRetryAt(result == AccountDeletionContentService.Result.COMPLETED
                    ? null : java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(10));
            userRepository.save(currentOwner);
        }
    }

    private record LockedReport(CheerPostReport report, UserEntity owner, CheerPost post) {
    }

    /**
     * UserEntity → AdminUserDto 변환
     */
    private AdminUserDto convertToAdminUserDto(UserEntity user, long postCount) {
        Long userId = Objects.requireNonNull(user.getId(), "User ID must not be null");
        String email = Objects.requireNonNull(user.getEmail(), "User email must not be null");
        String name = Objects.requireNonNull(user.getName(), "User name must not be null");

        return Objects.requireNonNull(AdminUserDto.builder()
                .id(userId)
                .email(email)
                .name(name)
                .favoriteTeam(user.getFavoriteTeam() != null ? user.getFavoriteTeam().getTeamId() : null)
                .createdAt(user.getCreatedAt())
                .postCount(postCount)
                .role(user.getRole())
                .build());
    }

    private AdminReportDto convertToAdminReportDto(CheerPostReport report) {
        String postContent = report.getPost() != null ? report.getPost().getContent() : null;
        String postPreview = postContent == null ? null
                : (postContent.length() > 120 ? postContent.substring(0, 120) + "..." : postContent);

        return Objects.requireNonNull(AdminReportDto.builder()
                .id(report.getId())
                .postId(report.getPost() != null ? report.getPost().getId() : null)
                .postPreview(postPreview)
                .reporterId(report.getReporter() != null ? report.getReporter().getId() : null)
                .reporterHandle(report.getReporter() != null ? report.getReporter().getHandle() : null)
                .reason(report.getReason() != null ? report.getReason().name() : null)
                .description(report.getDescription())
                .status(report.getStatus() != null ? report.getStatus().name() : null)
                .adminAction(report.getAdminAction() != null ? report.getAdminAction().name() : null)
                .adminMemo(report.getAdminMemo())
                .handledBy(report.getHandledBy())
                .handledAt(report.getHandledAt())
                .evidenceUrl(report.getEvidenceUrl())
                .requestedAction(report.getRequestedAction())
                .appealStatus(report.getAppealStatus() != null ? report.getAppealStatus().name() : null)
                .appealReason(report.getAppealReason())
                .appealCount(report.getAppealCount())
                .createdAt(report.getCreatedAt())
                .build());
    }

    private AdminReportDto convertToAdminReportListDto(AdminReportListProjection report) {
        String postContent = report.getPostContent();
        String postPreview = postContent == null ? null
                : (postContent.length() > 120 ? postContent.substring(0, 120) + "..." : postContent);

        return Objects.requireNonNull(AdminReportDto.builder()
                .id(report.getId())
                .postId(report.getPostId())
                .postPreview(postPreview)
                .reporterId(report.getReporterId())
                .reporterHandle(report.getReporterHandle())
                .reason(report.getReason() != null ? report.getReason().name() : null)
                .description(report.getDescription())
                .status(report.getStatus() != null ? report.getStatus().name() : null)
                .adminAction(report.getAdminAction() != null ? report.getAdminAction().name() : null)
                .adminMemo(report.getAdminMemo())
                .handledBy(report.getHandledBy())
                .handledAt(report.getHandledAt())
                .evidenceUrl(report.getEvidenceUrl())
                .requestedAction(report.getRequestedAction())
                .appealStatus(report.getAppealStatus() != null ? report.getAppealStatus().name() : null)
                .appealReason(report.getAppealReason())
                .appealCount(report.getAppealCount())
                .createdAt(report.getCreatedAt())
                .build());
    }

    private CheerPostReport.ReportStatus parseReportStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        try {
            return CheerPostReport.ReportStatus.valueOf(status.toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("지원하지 않는 신고 상태입니다: " + status);
        }
    }

    private ReportReason parseReportReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        try {
            return ReportReason.valueOf(reason.toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("지원하지 않는 신고 사유입니다: " + reason);
        }
    }

    private AuditLog.AuditAction toAuditAction(CheerPostReport.AdminAction action) {
        if (action == null) {
            return null;
        }
        return switch (action) {
            case TAKE_DOWN -> AuditLog.AuditAction.TAKE_DOWN_REPORT;
            case DISMISS -> AuditLog.AuditAction.DISMISS_REPORT;
            case RESTORE -> AuditLog.AuditAction.RESTORE_REPORT;
            case WARNING, REQUIRE_MODIFICATION -> AuditLog.AuditAction.WARN_REPEATED_INFRACTION;
        };
    }

    /**
     * 캐시 통계 조회 (관리자 전용)
     */
    public java.util.Map<String, Object> getCacheStats() {
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();

        var cacheNames = cacheManager.getCacheNames();
        for (String cacheName : cacheNames) {
            if (cacheName == null)
                continue;
            org.springframework.cache.Cache cache = cacheManager.getCache(Objects.requireNonNull(cacheName));
            if (cache != null) {
                Object nativeCache = cache.getNativeCache();
                if (nativeCache instanceof com.github.benmanes.caffeine.cache.Cache<?, ?> caffeineCache) {
                    com.github.benmanes.caffeine.cache.stats.CacheStats stats = caffeineCache.stats();
                    java.util.Map<String, Object> cacheInfo = new java.util.LinkedHashMap<>();
                    cacheInfo.put("size", caffeineCache.estimatedSize());
                    cacheInfo.put("hitCount", stats.hitCount());
                    cacheInfo.put("missCount", stats.missCount());
                    cacheInfo.put("hitRate", String.format("%.2f%%", stats.hitRate() * 100));
                    cacheInfo.put("evictionCount", stats.evictionCount());
                    result.put(Objects.requireNonNull(cacheName), cacheInfo);
                }
            }
        }

        return result;
    }

    public int upsertInningScores(String gameId, List<GameInningScoreRequestDto> scores) {
        return predictionService.upsertInningScores(gameId, scores);
    }

    public GameScoreSyncResultDto syncGameSnapshot(String gameId) {
        return predictionService.syncGameSnapshot(gameId);
    }

    public GameScoreSyncBatchResultDto syncGameSnapshotsByDateRange(LocalDate startDate, LocalDate endDate) {
        return predictionService.syncGameSnapshotsByDateRange(startDate, endDate);
    }

    public GameStatusMismatchBatchResultDto findGameStatusMismatchesByDateRange(LocalDate startDate, LocalDate endDate) {
        return predictionService.findGameStatusMismatchesByDateRange(startDate, endDate);
    }

    public GameStatusRepairBatchResultDto repairGameStatusMismatchesByDateRange(
            LocalDate startDate,
            LocalDate endDate,
            boolean dryRun
    ) {
        return predictionService.repairGameStatusMismatchesByDateRange(startDate, endDate, dryRun);
    }

    @Transactional(readOnly = true)
    public List<AdminNonCanonicalCleanupTrackerDto> getNonCanonicalCleanupTrackers() {
        return nonCanonicalCleanupTrackerRepository.findAllByOrderByUpdatedAtDesc().stream()
                .map(this::convertToNonCanonicalCleanupTrackerDto)
                .collect(Collectors.toList());
    }

    @Transactional
    public AdminNonCanonicalCleanupTrackerDto upsertNonCanonicalCleanupTracker(
            LocalDate startDate,
            LocalDate endDate,
            AdminNonCanonicalCleanupTrackerUpsertRequest request,
            Long adminId
    ) {
        LocalDate resolvedEndDate = endDate != null ? endDate : startDate;
        if (resolvedEndDate.isBefore(startDate)) {
            throw new IllegalArgumentException("종료일은 시작일보다 빠를 수 없습니다.");
        }

        LocalDateTime updatedAt = LocalDateTime.now();
        String normalizedStatus = normalizeCleanupTrackerStatus(request.status());
        List<String> normalizedGameIds = normalizeCleanupTrackerGameIds(request.gameIds());

        AdminNonCanonicalCleanupTrackerEntity entity = nonCanonicalCleanupTrackerRepository
                .findByStartDateAndEndDate(startDate, resolvedEndDate)
                .orElseGet(() -> AdminNonCanonicalCleanupTrackerEntity.builder()
                        .startDate(startDate)
                        .endDate(resolvedEndDate)
                        .status(normalizedStatus)
                        .updatedAt(updatedAt)
                        .gameIds(new ArrayList<>())
                        .build());

        entity.applyUpdate(
                trimToNull(request.ticketUrl()),
                trimToNull(request.assignee()),
                normalizedStatus,
                trimToNull(request.note()),
                updatedAt,
                adminId,
                normalizedGameIds
        );

        return convertToNonCanonicalCleanupTrackerDto(nonCanonicalCleanupTrackerRepository.save(entity));
    }

    @Transactional
    public void deleteNonCanonicalCleanupTracker(LocalDate startDate, LocalDate endDate) {
        LocalDate resolvedEndDate = endDate != null ? endDate : startDate;
        nonCanonicalCleanupTrackerRepository.findByStartDateAndEndDate(startDate, resolvedEndDate)
                .ifPresent(nonCanonicalCleanupTrackerRepository::delete);
    }

    private AdminNonCanonicalCleanupTrackerDto convertToNonCanonicalCleanupTrackerDto(
            AdminNonCanonicalCleanupTrackerEntity entity
    ) {
        return new AdminNonCanonicalCleanupTrackerDto(
                entity.getStartDate(),
                entity.getEndDate(),
                entity.getTicketUrl(),
                entity.getAssignee(),
                entity.getStatus(),
                entity.getNote(),
                entity.getUpdatedAt(),
                entity.getGameIds() == null ? List.of() : List.copyOf(entity.getGameIds())
        );
    }

    private String normalizeCleanupTrackerStatus(String status) {
        String normalized = trimToNull(status);
        if (normalized == null) {
            return "draft";
        }

        String lowerCase = normalized.toLowerCase(Locale.ROOT);
        if (!NON_CANONICAL_TRACKER_STATUSES.contains(lowerCase)) {
            throw new IllegalArgumentException("지원하지 않는 정제 티켓 상태입니다: " + status);
        }
        return lowerCase;
    }

    private List<String> normalizeCleanupTrackerGameIds(List<String> gameIds) {
        if (gameIds == null) {
            return List.of();
        }

        return gameIds.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .distinct()
                .collect(Collectors.toList());
    }

    private String trimToNull(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.trim();
    }
}
