package com.example.notification.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.common.exception.AuthenticationRequiredException;
import com.example.notification.dto.NotificationCategorySummaryDto;
import com.example.notification.entity.Notification.NotificationType;
import com.example.notification.repository.NotificationRepository;
import com.example.notification.repository.NotificationRepository.UnreadTypeCount;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class NotificationCategorySummaryServiceTest {

    @Mock
    private NotificationRepository notificationRepository;

    @InjectMocks
    private NotificationCategorySummaryService service;

    @Test
    @DisplayName("읽지 않은 알림을 메이트·응원석·승부예측·보안 카테고리별로 집계한다")
    void aggregatesUnreadCountsByCategory() {
        when(notificationRepository.countUnreadGroupedByType(1L))
                .thenReturn(List.of(
                        unreadCount(NotificationType.GAME_DAY_REMINDER, 1L),
                        unreadCount(NotificationType.APPLICATION_APPROVED, 2L),
                        unreadCount(NotificationType.POST_COMMENT, 1L),
                        unreadCount(NotificationType.PREDICTION_DEADLINE_REMINDER, 1L),
                        unreadCount(NotificationType.NEW_DEVICE_LOGIN, 1L)));

        NotificationCategorySummaryDto summary = service.getCategorySummary(1L);

        assertThat(summary.totalUnread()).isEqualTo(6);
        assertThat(summary.mateUnread()).isEqualTo(3);
        assertThat(summary.cheerUnread()).isEqualTo(1);
        assertThat(summary.predictionUnread()).isEqualTo(1);
        assertThat(summary.securityUnread()).isEqualTo(1);
    }

    @Test
    @DisplayName("알림이 없으면 모든 카테고리 건수를 0으로 반환한다")
    void returnsZeroSummaryWhenEmpty() {
        when(notificationRepository.countUnreadGroupedByType(2L)).thenReturn(List.of());

        NotificationCategorySummaryDto summary = service.getCategorySummary(2L);

        assertThat(summary.totalUnread()).isZero();
        assertThat(summary.mateUnread()).isZero();
        assertThat(summary.cheerUnread()).isZero();
        assertThat(summary.predictionUnread()).isZero();
        assertThat(summary.securityUnread()).isZero();
    }

    @Test
    @DisplayName("순위 예측 정산 알림도 승부예측 카테고리에 포함한다")
    void countsRankingPredictionSettledUnderPrediction() {
        when(notificationRepository.countUnreadGroupedByType(3L))
                .thenReturn(List.of(unreadCount(NotificationType.RANKING_PREDICTION_SETTLED, 1L)));

        NotificationCategorySummaryDto summary = service.getCategorySummary(3L);

        assertThat(summary.totalUnread()).isEqualTo(1);
        assertThat(summary.predictionUnread()).isEqualTo(1);
    }

    @Test
    @DisplayName("유효하지 않은 userId로 조회하면 인증 예외를 던지고 저장소를 호출하지 않는다")
    void throwsWhenUserIdIsInvalid() {
        assertThatThrownBy(() -> service.getCategorySummary(null))
                .isInstanceOf(AuthenticationRequiredException.class);
        assertThatThrownBy(() -> service.getCategorySummary(0L))
                .isInstanceOf(AuthenticationRequiredException.class);
        assertThatThrownBy(() -> service.getCategorySummary(-1L))
                .isInstanceOf(AuthenticationRequiredException.class);

        verifyNoInteractions(notificationRepository);
    }

    private static UnreadTypeCount unreadCount(NotificationType type, long count) {
        return new UnreadTypeCount() {
            @Override
            public NotificationType getType() {
                return type;
            }

            @Override
            public long getUnreadCount() {
                return count;
            }
        };
    }
}
