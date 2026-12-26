package com.example.admin.service;

import com.example.admin.dto.AdminReportActionReq;
import com.example.admin.dto.AdminReportAppealDecisionReq;
import com.example.admin.dto.AdminReportAppealReq;
import com.example.admin.dto.AdminReportDto;
import com.example.admin.entity.AuditLog;
import com.example.admin.repository.AuditLogRepository;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.auth.service.AccountDeletionContentService;
import com.example.auth.service.AccountDeletionIdentityService;
import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.domain.CheerPostReport;
import com.example.cheerboard.domain.ReportReason;
import com.example.cheerboard.repo.AdminReportListProjection;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.repo.CheerReportRepo;
import com.example.cheerboard.retention.ReportEvidenceMediaRetentionRepository;
import com.example.cheerboard.service.CheerPurgeCoordination;
import com.example.common.exception.ConflictBusinessException;
import com.example.media.repository.MediaAssetRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.hibernate.Hibernate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 관리자 신고 케이스 및 이의제기 처리 서비스
 */
@Service
@RequiredArgsConstructor
public class AdminReportService {

    private static final LocalDateTime REPORT_FILTER_MIN_AT = LocalDateTime.of(1970, 1, 1, 0, 0);
    private static final LocalDateTime REPORT_FILTER_MAX_AT = LocalDateTime.of(9999, 12, 31, 23, 59, 59);

    private final UserRepository userRepository;
    private final CheerPostRepo cheerPostRepository;
    private final CheerReportRepo cheerReportRepo;
    private final MediaAssetRepository mediaAssetRepository;
    private final ReportEvidenceMediaRetentionRepository evidenceRetentionRepository;
    private final AuditLogRepository auditLogRepository;
    private final AccountDeletionContentService accountDeletionContentService;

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
        AdminReportDto dto = convertToAdminReportListDto(report);
        dto.setPostContent(report.getPostContent());
        return dto;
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
            CheerPurgeCoordination.assertNoStartedPurge(cheerPostRepository, locked.owner().getId());
            CheerPurgeCoordination.assertNoOwnedReservedAssets(mediaAssetRepository, locked.owner().getId());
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
        CheerPurgeCoordination.assertNoStartedPurge(cheerPostRepository, locked.owner().getId());
        CheerPurgeCoordination.assertNoOwnedReservedAssets(mediaAssetRepository, locked.owner().getId());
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
                    ? null : LocalDateTime.now(ZoneOffset.UTC).plusMinutes(10));
            userRepository.save(currentOwner);
        }
    }

    private record LockedReport(CheerPostReport report, UserEntity owner, CheerPost post) {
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
}
