package com.example.cheerboard.retention;

import com.example.admin.entity.AuditLog;
import com.example.admin.repository.AuditLogRepository;
import java.time.LocalDateTime;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

/**
 * 신고 증거 미디어 보관에 대한 관리자 결정(연장 승인, 법적 보존, 삭제 해제)과
 * 감사 로그·이력 기록을 담당한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReportEvidenceRetentionAdminService {

    private static final Set<String> ADMIN_AUTHORITIES = Set.of("ROLE_ADMIN", "ROLE_SUPER_ADMIN");
    private static final String DELETE_IN_PROGRESS =
            "삭제가 시작되어 보존을 보장할 수 없습니다. 관리자 검토가 필요합니다.";
    private static final int MAX_CASE_REF_LENGTH = 64;
    private static final int MAX_BASIS_LENGTH = 512;
    private static final int MAX_AUDIT_DESCRIPTION_LENGTH = 500;
    private static final int MAX_AUDIT_VALUE_LENGTH = 100;

    private final ReportEvidenceMediaRetentionRepository retentionRepository;
    private final ReportEvidenceMediaRetentionEventRepository eventRepository;
    private final AuditLogRepository auditLogRepository;

    /**
     * 연장을 승인한다. 활성 사건이 있어야 하고, 사건 번호는 이 게시글의 미결 신고여야 하며, 기한은 90일 상한을 넘을 수 없다.
     * 승인 대기 중인 행(긴급 검토, 삭제 대기)도 연장할 수 있다. 연장하면 활성 상태로 되돌린다.
     * 저장소 삭제가 시작된 행은 재시도 점유가 끝난 뒤에도 거부한다.
     */
    void approveExtensionAt(Long retentionId, LocalDateTime until, String caseRef, LocalDateTime now) {
        String approver = requireAdministrator();
        if (until == null) {
            throw new IllegalArgumentException("연장 기한이 필요합니다.");
        }
        String ref = requireText(caseRef, MAX_CASE_REF_LENGTH, "연장에는 사건 번호가 필요합니다.");
        ReportEvidenceMediaRetention row = findRowForUpdate(retentionId);
        if (row.hasDeletionStarted()) {
            throw new IllegalStateException(DELETE_IN_PROGRESS);
        }
        if (row.getStatus() != ReportEvidenceMediaStatus.ACTIVE
                && row.getStatus() != ReportEvidenceMediaStatus.URGENT_REVIEW
                && row.getStatus() != ReportEvidenceMediaStatus.DELETE_PENDING) {
            throw new IllegalStateException("이 상태의 미디어는 연장할 수 없습니다.");
        }
        if (!retentionRepository.hasOpenCase(row.getPostId())) {
            throw new IllegalStateException("활성 사건이 없으면 연장할 수 없습니다.");
        }
        if (!isOpenReportOfPost(ref, row.getPostId())) {
            throw new IllegalArgumentException("사건 번호가 이 게시글의 미결 신고와 일치하지 않습니다.");
        }
        if (row.getHardLimitAt() == null) {
            throw new IllegalStateException("최초 삭제 요청일이 없는 미디어는 연장 대상이 아닙니다.");
        }
        if (!until.isAfter(now)) {
            throw new IllegalArgumentException("연장 기한은 현재 시각 이후여야 합니다.");
        }
        if (until.isAfter(row.getHardLimitAt())) {
            throw new IllegalArgumentException("연장 기한은 최초 삭제 요청일 기준 90일을 넘을 수 없습니다.");
        }
        String previous = row.getExtensionUntil() == null ? null : row.getExtensionUntil().toString();
        String previousApprover = row.getExtensionApprovedBy();
        row.approveExtension(until, ref, approver, now);
        if (row.getStatus() != ReportEvidenceMediaStatus.ACTIVE) {
            row.reactivate(now);
        }
        audit(approver, row, AuditLog.AuditAction.EVIDENCE_EXTENSION_APPROVED, previous, until.toString());
        recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.EXTENSION_APPROVED, null, approver, ref,
                previous, until.toString(), null, previousApprover, null, now);
    }

    /**
     * 법적 보존 근거와 검토 기한을 기록한다. 검토 기한은 현재 시각부터 1년을 넘을 수 없다.
     * 삭제 대기나 긴급 검토 중인 행에 걸면 활성 상태로 되돌려 삭제를 막는다. 근거의 적법성은 이 코드가 판단하지 않는다.
     * 기존 근거와 승인자는 이력에 남기므로 재보존해도 첫 기록이 사라지지 않는다.
     */
    void placeLegalHoldAt(Long retentionId, String basis, LocalDateTime reviewDueAt, LocalDateTime now) {
        String approver = requireAdministrator();
        ReportEvidenceMediaRetention row = findRowForUpdate(retentionId);
        if (row.hasDeletionStarted()) {
            throw new IllegalStateException(DELETE_IN_PROGRESS);
        }
        if (row.getStatus() == ReportEvidenceMediaStatus.DELETED
                || row.getStatus() == ReportEvidenceMediaStatus.RESOLVED_RESTORED) {
            throw new IllegalStateException("이 상태의 미디어에는 보존 근거를 기록할 수 없습니다.");
        }
        String text = requireText(basis, MAX_BASIS_LENGTH, "법적 보존에는 근거가 필요합니다.");
        if (reviewDueAt == null || !reviewDueAt.isAfter(now)) {
            throw new IllegalArgumentException("법적 보존에는 미래의 검토 기한이 필요합니다.");
        }
        if (reviewDueAt.isAfter(now.plus(ReportEvidenceRetentionPolicy.MAX_LEGAL_REVIEW))) {
            throw new IllegalArgumentException("법적 보존 검토 기한은 현재 시각부터 1년을 넘을 수 없습니다.");
        }
        String previous = row.getLegalReviewDueAt() == null ? null : row.getLegalReviewDueAt().toString();
        String previousBasis = row.getLegalBasis();
        String previousApprover = row.getLegalHoldApprovedBy();
        row.placeLegalHold(text, reviewDueAt, approver, now);
        if (row.getStatus() == ReportEvidenceMediaStatus.DELETE_PENDING
                || row.getStatus() == ReportEvidenceMediaStatus.URGENT_REVIEW
                || row.getStatus() == ReportEvidenceMediaStatus.REVIEW_REQUIRED) {
            row.reactivate(now);
        }
        audit(approver, row, AuditLog.AuditAction.EVIDENCE_LEGAL_HOLD_PLACED, previous, reviewDueAt.toString());
        recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.LEGAL_HOLD_PLACED, null, approver, null,
                previous, reviewDueAt.toString(), text, previousApprover, previousBasis, now);
    }

    /**
     * 운영자가 검토 대기 기록을 삭제 대기로 넘긴다. 사건 번호는 이 게시글의 미결 신고여야 하고, 사유는 필수다.
     * 승인은 승인한 사건이 이 게시글의 유일한 미결 사건이고 이의제기가 없는 동안에만 유효하다. 사건이 바뀌면
     * 삭제 시점에 다시 검토로 돌아간다.
     */
    void releaseForDeletionAt(Long retentionId, String caseRef, String note, LocalDateTime now) {
        String approver = requireAdministrator();
        ReportEvidenceMediaRetention row = findRowForUpdate(retentionId);
        if (row.isDeleteClaimed(now)) {
            throw new IllegalStateException(DELETE_IN_PROGRESS);
        }
        if (row.getStatus() != ReportEvidenceMediaStatus.REVIEW_REQUIRED) {
            throw new IllegalStateException("검토 대기 상태의 미디어만 삭제 승인할 수 있습니다.");
        }
        String ref = requireText(caseRef, MAX_CASE_REF_LENGTH, "삭제 승인에는 사건 번호가 필요합니다.");
        if (!isOpenReportOfPost(ref, row.getPostId())) {
            throw new IllegalArgumentException("사건 번호가 이 게시글의 미결 신고와 일치하지 않습니다.");
        }
        String text = requireText(note, MAX_BASIS_LENGTH, "삭제 승인에는 사유가 필요합니다.");
        row.releaseForDeletion(ref, now);
        audit(approver, row, AuditLog.AuditAction.EVIDENCE_RELEASED_FOR_DELETION, null, ref);
        recordEvent(row, ReportEvidenceMediaRetentionEvent.EventType.RELEASED_FOR_DELETION,
                ReportEvidenceDeleteReason.OPERATOR_RELEASED, approver, ref, null, null, text, null, null, now);
    }

    /** 짧은 트랜잭션 안에서 행을 잠근다. 외부 저장소 호출은 이 잠금 밖에서 한다. */
    private ReportEvidenceMediaRetention findRowForUpdate(Long retentionId) {
        return retentionRepository.findByIdForUpdate(retentionId)
                .orElseThrow(() -> new IllegalArgumentException("보관 기록을 찾을 수 없습니다: " + retentionId));
    }

    /**
     * 연장과 법적 보존은 관리자만 기록할 수 있다. 권한이 없거나 로그인하지 않은 호출은 거부한다.
     * 기록되는 승인자는 현재 인증 주체의 이름이며, 관리자 계정 번호여야 한다.
     */
    private static String requireAdministrator() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            log.warn("보존 기록 변경 거부: 인증되지 않은 호출");
            throw new AccessDeniedException("로그인한 관리자만 보존 기록을 변경할 수 있습니다.");
        }
        boolean administrator = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(ADMIN_AUTHORITIES::contains);
        String name = authentication.getName();
        if (!administrator || isBlank(name) || !name.matches("\\d{1,18}")) {
            log.warn("보존 기록 변경 거부: 관리자 권한 또는 계정 번호 없음");
            throw new AccessDeniedException("로그인한 관리자만 보존 기록을 변경할 수 있습니다.");
        }
        return name;
    }

    /**
     * 관리자 결정을 감사 기록으로 남긴다. 이전 값과 새 값을 함께 남겨서, 두 번째 결정이 첫 번째 기록을 지우지 않게 한다.
     * 기록에는 저장소 경로나 사용자 이름 대신 식별자와 시각만 넣는다.
     */
    private void audit(String approver, ReportEvidenceMediaRetention row, AuditLog.AuditAction action,
                       String oldValue, String newValue) {
        auditLogRepository.save(AuditLog.builder()
                .adminId(Long.valueOf(approver))
                .targetUserId(row.getOwnerUserId())
                .action(action)
                .oldValue(truncate(oldValue, MAX_AUDIT_VALUE_LENGTH))
                .newValue(truncate(newValue, MAX_AUDIT_VALUE_LENGTH))
                .description(truncate("retentionId=" + row.getId() + ", postId=" + row.getPostId(),
                        MAX_AUDIT_DESCRIPTION_LENGTH))
                .build());
        log.info("신고 증거 보존 결정 감사 기록: action={}, retentionId={}", action, row.getId());
    }

    private void recordEvent(ReportEvidenceMediaRetention row, ReportEvidenceMediaRetentionEvent.EventType type,
                             ReportEvidenceDeleteReason reason, String actor, String caseRef, String previousValue,
                             String newValue, String basisText, String previousActor, String previousBasis,
                             LocalDateTime now) {
        eventRepository.save(ReportEvidenceMediaRetentionEvent.builder()
                .retentionId(row.getId())
                .eventType(type)
                .reason(reason)
                .actor(actor)
                .caseRef(truncate(caseRef, MAX_CASE_REF_LENGTH))
                .previousValue(truncate(previousValue, MAX_AUDIT_VALUE_LENGTH))
                .newValue(truncate(newValue, MAX_AUDIT_VALUE_LENGTH))
                .basisText(truncate(basisText, MAX_BASIS_LENGTH))
                .previousBasis(truncate(previousBasis, MAX_BASIS_LENGTH))
                .previousActor(truncate(previousActor, MAX_CASE_REF_LENGTH))
                .createdAt(now)
                .build());
    }

    /** 사건 번호는 이 게시글에 아직 결정되지 않은 신고의 번호여야 한다. */
    private boolean isOpenReportOfPost(String caseRef, Long postId) {
        return retentionRepository.findOpenReportIds(postId).stream()
                .anyMatch(reportId -> String.valueOf(reportId).equals(caseRef));
    }

    private static String requireText(String value, int maxLength, String message) {
        if (isBlank(value)) {
            throw new IllegalArgumentException(message);
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(message + " (최대 " + maxLength + "자)");
        }
        return trimmed;
    }

    private static String truncate(String text, int maxLength) {
        if (text == null) {
            return null;
        }
        return text.length() <= maxLength ? text : text.substring(0, maxLength);
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}
