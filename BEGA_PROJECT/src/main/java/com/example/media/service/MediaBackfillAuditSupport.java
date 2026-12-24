package com.example.media.service;

import com.example.cheerboard.storage.config.StorageConfig;
import com.example.cheerboard.storage.strategy.StorageStrategy;
import com.example.media.dto.MediaBackfillIssueSample;
import com.example.media.entity.MediaDomain;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 미디어 백필 드라이런 감사(dry-run audit) 및 경로 분류/샘플 수집 유틸리티
 */
@Service
@RequiredArgsConstructor
public class MediaBackfillAuditSupport {

    private static final int MAX_AFFECTED_SAMPLES = 10;

    private final StorageStrategy storageStrategy;
    private final StorageConfig storageConfig;
    private final MediaObjectKeyGuard mediaObjectKeyGuard;

    void auditProfileDryRun(Long userId, String profilePath, String feedPath, BackfillAudit audit) {
        auditProfilePath("userId=" + userId + ":profile", userId, profilePath, false, audit);
        auditProfilePath("userId=" + userId + ":feed", userId, feedPath, true, audit);
    }

    private void auditProfilePath(
            String subject,
            Long userId,
            String storagePath,
            boolean allowFeedPath,
            BackfillAudit audit) {
        if (!StringUtils.hasText(storagePath)) {
            return;
        }
        if (isExternalUrl(storagePath)) {
            audit.record("EXTERNAL_PROFILE_URL_RETAINED", subject, storagePath, "external profile URL retained");
            return;
        }
        if (MediaDomain.PROFILE.isManagedPath(storagePath)) {
            MediaObjectKeyGuard.KeyDecision decision =
                    mediaObjectKeyGuard.evaluateProfileReadKey(storagePath, userId, allowFeedPath);
            recordRejectedDecision(decision, subject, storagePath, audit);
            return;
        }
        if (storagePath.startsWith("profiles/")) {
            MediaObjectKeyGuard.KeyDecision decision = allowFeedPath
                    ? mediaObjectKeyGuard.evaluateProfileReadKey(storagePath, userId, true)
                    : mediaObjectKeyGuard.evaluateProfileWriteKey(storagePath, userId);
            recordDecision(decision, subject, storagePath, MediaDomain.PROFILE, audit);
            return;
        }
        audit.recordManual("UNSUPPORTED_KEY", subject, storagePath, "unsupported profile storage key");
    }

    void auditDiaryDryRun(Long diaryId, Long ownerUserId, Collection<String> storagePaths, BackfillAudit audit) {
        if (storagePaths == null || storagePaths.isEmpty()) {
            return;
        }
        for (String storagePath : storagePaths) {
            String subject = "diaryId=" + diaryId;
            if (!StringUtils.hasText(storagePath)) {
                continue;
            }
            if (MediaDomain.DIARY.isManagedPath(storagePath)) {
                MediaObjectKeyGuard.KeyDecision decision =
                        mediaObjectKeyGuard.evaluateDiaryReadKey(storagePath, ownerUserId, diaryId);
                recordRejectedDecision(decision, subject, storagePath, audit);
                continue;
            }
            if (storagePath.startsWith("diary/")) {
                MediaObjectKeyGuard.KeyDecision decision =
                        mediaObjectKeyGuard.evaluateDiaryReadKey(storagePath, ownerUserId, diaryId);
                recordDecision(decision, subject, storagePath, MediaDomain.DIARY, audit);
                continue;
            }
            audit.recordManual("UNSUPPORTED_KEY", subject, storagePath, "unsupported diary storage key");
        }
    }

    void auditChatDryRun(Long messageId, Long senderId, String storagePath, BackfillAudit audit) {
        if (!StringUtils.hasText(storagePath)) {
            return;
        }
        String subject = "messageId=" + messageId;
        if (MediaDomain.CHAT.isManagedPath(storagePath)) {
            MediaObjectKeyGuard.KeyDecision decision =
                    mediaObjectKeyGuard.evaluateChatReadKey(storagePath, senderId);
            recordRejectedDecision(decision, subject, storagePath, audit);
            return;
        }
        if (storagePath.startsWith("chat/")) {
            MediaObjectKeyGuard.KeyDecision decision =
                    mediaObjectKeyGuard.evaluateChatReadKey(storagePath, senderId);
            recordDecision(decision, subject, storagePath, MediaDomain.CHAT, audit);
            return;
        }
        audit.recordManual("UNSUPPORTED_KEY", subject, storagePath, "unsupported chat storage key");
    }

    private void recordDecision(
            MediaObjectKeyGuard.KeyDecision decision,
            String subject,
            String storagePath,
            MediaDomain domain,
            BackfillAudit audit) {
        if (decision.allowed()) {
            audit.record(decision.reason().name(), subject, storagePath, "legacy key retained");
            auditLegacyObjectExists(domain, subject, storagePath, audit);
            return;
        }
        recordRejectedDecision(decision, subject, storagePath, audit);
    }

    private void recordRejectedDecision(
            MediaObjectKeyGuard.KeyDecision decision,
            String subject,
            String storagePath,
            BackfillAudit audit) {
        if (decision.allowed() || decision.reason() == MediaObjectKeyGuard.DecisionReason.BLANK) {
            return;
        }
        audit.recordManual(decision.reason().name(), subject, storagePath, "media key guard rejected key");
    }

    private void auditLegacyObjectExists(
            MediaDomain domain,
            String subject,
            String storagePath,
            BackfillAudit audit) {
        try {
            boolean exists = Boolean.TRUE.equals(storageStrategy.exists(domain.resolveBucket(storageConfig), storagePath).block());
            if (!exists) {
                audit.recordManual("LEGACY_OBJECT_MISSING", subject, storagePath, "storage object missing");
            }
        } catch (RuntimeException ex) {
            audit.recordManual("LEGACY_OBJECT_MISSING", subject, storagePath, ex.getMessage());
        }
    }

    static boolean isLegacyInternalPath(MediaDomain domain, String storagePath) {
        if (!StringUtils.hasText(storagePath)) {
            return false;
        }

        return switch (domain) {
            case PROFILE -> storagePath.startsWith("profiles/");
            case DIARY -> storagePath.startsWith("diary/");
            case SEAT_VIEW -> false;
            case CHAT -> storagePath.startsWith("chat/");
            case CHEER -> false;
        };
    }

    static boolean isExternalUrl(String storagePath) {
        if (!StringUtils.hasText(storagePath)) {
            return false;
        }
        String normalized = storagePath.strip().toLowerCase(java.util.Locale.ROOT);
        return normalized.startsWith("http://") || normalized.startsWith("https://");
    }

    static boolean shouldClearBrokenLegacyChatImage(
            boolean apply,
            boolean clearBrokenChatImages,
            String storagePath,
            RuntimeException exception) {
        if (!apply || !clearBrokenChatImages || !isLegacyInternalPath(MediaDomain.CHAT, storagePath)) {
            return false;
        }
        String message = exception.getMessage();
        if (!StringUtils.hasText(message)) {
            return false;
        }
        return message.contains("이미지 치수 확인 실패")
                || message.contains("이미지 데이터를 읽을 수 없습니다")
                || message.contains("스토리지 객체를 읽을 수 없습니다");
    }

    static List<String> managedKeys(Collection<String> values, MediaDomain domain) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }

        List<String> managedKeys = new ArrayList<>();
        for (String value : values) {
            if (StringUtils.hasText(value) && domain.isManagedPath(value)) {
                managedKeys.add(value);
            }
        }
        return managedKeys;
    }

    static int countLegacyPaths(Collection<String> values, MediaDomain domain) {
        if (values == null || values.isEmpty()) {
            return 0;
        }

        int count = 0;
        for (String value : values) {
            if (StringUtils.hasText(value) && !domain.isManagedPath(value)) {
                count++;
            }
        }
        return count;
    }

    static void addSample(List<String> target, String value) {
        if (!StringUtils.hasText(value) || target.size() >= MAX_AFFECTED_SAMPLES) {
            return;
        }
        target.add(value);
    }

    static void collectLegacySamples(
            List<String> target,
            String prefix,
            Collection<String> values,
            MediaDomain domain) {
        if (values == null || values.isEmpty()) {
            return;
        }
        for (String value : values) {
            if (StringUtils.hasText(value) && !domain.isManagedPath(value)) {
                addSample(target, prefix + ":" + value);
            }
        }
    }

    static String safeJoin(String primary, String secondary) {
        if (StringUtils.hasText(primary) && StringUtils.hasText(secondary)) {
            return primary + "," + secondary;
        }
        if (StringUtils.hasText(primary)) {
            return primary;
        }
        if (StringUtils.hasText(secondary)) {
            return secondary;
        }
        return "";
    }

    static String normalizeBlank(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        return value.strip();
    }

    static final class BackfillAudit {
        private final Map<String, Integer> counts = new LinkedHashMap<>();
        private final List<MediaBackfillIssueSample> samples = new ArrayList<>();
        private int manualReviewCount;

        void record(String type, String subject, String objectKey, String detail) {
            counts.merge(type, 1, Integer::sum);
            addSample(type, subject, objectKey, detail);
        }

        void recordManual(String type, String subject, String objectKey, String detail) {
            manualReviewCount++;
            record(type, subject, objectKey, detail);
        }

        int manualReviewCount() {
            return manualReviewCount;
        }

        Map<String, Integer> counts() {
            return Map.copyOf(counts);
        }

        List<MediaBackfillIssueSample> samples() {
            return List.copyOf(samples);
        }

        private void addSample(String type, String subject, String objectKey, String detail) {
            if (samples.size() >= MAX_AFFECTED_SAMPLES) {
                return;
            }
            samples.add(new MediaBackfillIssueSample(type, subject, objectKey, detail));
        }
    }
}
