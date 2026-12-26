package com.example.notification.service;

import com.example.common.exception.AuthenticationRequiredException;
import com.example.notification.dto.NotificationCategorySummaryDto;
import com.example.notification.entity.Notification.NotificationType;
import com.example.notification.repository.NotificationRepository;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class NotificationCategorySummaryService {

    private final NotificationRepository notificationRepository;

    public NotificationCategorySummaryDto getCategorySummary(Long userId) {
        if (userId == null || userId <= 0) {
            throw new AuthenticationRequiredException("인증이 필요합니다.");
        }

        List<NotificationRepository.UnreadTypeCount> counts = notificationRepository.countUnreadGroupedByType(userId);
        if (counts == null || counts.isEmpty()) {
            return new NotificationCategorySummaryDto(0, 0, 0, 0, 0);
        }

        int totalUnread = 0;
        int mateUnread = 0;
        int cheerUnread = 0;
        int predictionUnread = 0;
        int securityUnread = 0;

        for (NotificationRepository.UnreadTypeCount row : counts) {
            if (row == null || row.getUnreadCount() <= 0) {
                continue;
            }
            int count = Math.toIntExact(row.getUnreadCount());
            totalUnread += count;
            NotificationType type = row.getType();
            if (type == null) {
                continue;
            }
            if (type.referencesParty()) {
                mateUnread += count;
            } else if (type == NotificationType.RANKING_PREDICTION_SETTLED
                    || type == NotificationType.PREDICTION_DEADLINE_REMINDER) {
                predictionUnread += count;
            } else if (type == NotificationType.NEW_DEVICE_LOGIN) {
                securityUnread += count;
            } else {
                cheerUnread += count;
            }
        }

        return new NotificationCategorySummaryDto(
                totalUnread,
                mateUnread,
                cheerUnread,
                predictionUnread,
                securityUnread);
    }
}
