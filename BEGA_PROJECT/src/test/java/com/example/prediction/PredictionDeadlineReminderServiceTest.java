package com.example.prediction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.auth.repository.UserRepository;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.notification.entity.Notification;
import com.example.notification.repository.NotificationRepository;
import com.example.notification.service.NotificationService;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class PredictionDeadlineReminderServiceTest {

    private final GameRepository gameRepository = mock(GameRepository.class);
    private final PredictionRepository predictionRepository = mock(PredictionRepository.class);
    private final UserRepository userRepository = mock(UserRepository.class);
    private final NotificationRepository notificationRepository = mock(NotificationRepository.class);
    private final NotificationService notificationService = mock(NotificationService.class);

    private final PredictionDeadlineReminderService service = new PredictionDeadlineReminderService(
            gameRepository,
            predictionRepository,
            userRepository,
            notificationRepository,
            notificationService);

    @Test
    void sendsReminderToUnvotedFavoriteTeamUserWithinWindow() {
        LocalDate today = LocalDate.of(2026, 7, 11);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(18, 0));
        MatchRangeProjection game = mockGame("20260711LGDB0", today, LocalTime.of(18, 30), "LG", "DB", "SCHEDULED");

        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(today), anyList()))
                .thenReturn(List.of(game));
        when(userRepository.findActiveUserIdsByFavoriteTeamIds(List.of("LG", "DB")))
                .thenReturn(List.of(101L));
        when(predictionRepository.findByGameId("20260711LGDB0")).thenReturn(List.of());
        when(notificationRepository.existsByUserIdAndTypeAndCreatedAtAfter(
                101L, Notification.NotificationType.PREDICTION_DEADLINE_REMINDER, today.atStartOfDay()))
                .thenReturn(false);

        int sent = service.sendUpcomingGameReminders(now, 15, 45);

        assertThat(sent).isEqualTo(1);
        verify(notificationService).createNotification(
                eq(101L),
                eq(Notification.NotificationType.PREDICTION_DEADLINE_REMINDER),
                eq("승부예측 마감 임박"),
                contains("DB vs LG (18:30)"),
                isNull());
    }

    @Test
    void skipsUsersWhoAlreadyVotedOnGame() {
        LocalDate today = LocalDate.of(2026, 7, 11);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(18, 0));
        MatchRangeProjection game = mockGame("20260711LGDB0", today, LocalTime.of(18, 30), "LG", "DB", "SCHEDULED");

        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(today), anyList()))
                .thenReturn(List.of(game));
        when(userRepository.findActiveUserIdsByFavoriteTeamIds(List.of("LG", "DB")))
                .thenReturn(List.of(101L));
        when(predictionRepository.findByGameId("20260711LGDB0"))
                .thenReturn(List.of(new Prediction("20260711LGDB0", 101L, "home")));

        int sent = service.sendUpcomingGameReminders(now, 15, 45);

        assertThat(sent).isZero();
        verify(notificationService, never()).createNotification(any(), any(), any(), any(), any());
    }

    @Test
    void skipsUsersWhoAlreadyReceivedReminderToday() {
        LocalDate today = LocalDate.of(2026, 7, 11);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(18, 0));
        MatchRangeProjection game = mockGame("20260711LGDB0", today, LocalTime.of(18, 30), "LG", "DB", "SCHEDULED");

        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(today), anyList()))
                .thenReturn(List.of(game));
        when(userRepository.findActiveUserIdsByFavoriteTeamIds(List.of("LG", "DB")))
                .thenReturn(List.of(101L));
        when(predictionRepository.findByGameId("20260711LGDB0")).thenReturn(List.of());
        when(notificationRepository.existsByUserIdAndTypeAndCreatedAtAfter(
                101L, Notification.NotificationType.PREDICTION_DEADLINE_REMINDER, today.atStartOfDay()))
                .thenReturn(true);

        int sent = service.sendUpcomingGameReminders(now, 15, 45);

        assertThat(sent).isZero();
        verify(notificationService, never()).createNotification(any(), any(), any(), any(), any());
    }

    @Test
    void skipsGamesOutsideLeadWindowOrAlreadyLive() {
        LocalDate today = LocalDate.of(2026, 7, 11);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(16, 0));
        MatchRangeProjection tooFar = mockGame("20260711LGDB0", today, LocalTime.of(18, 30), "LG", "DB", "SCHEDULED");
        MatchRangeProjection alreadyLive = mockGame("20260711SSKT0", today, LocalTime.of(16, 30), "SS", "KT", "LIVE");

        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(today), anyList()))
                .thenReturn(List.of(tooFar, alreadyLive));

        int sent = service.sendUpcomingGameReminders(now, 15, 45);

        assertThat(sent).isZero();
        verify(userRepository, never()).findActiveUserIdsByFavoriteTeamIds(any());
    }

    @Test
    void skipsGamesWhoseStatusNoLongerAcceptsVotes() {
        LocalDate today = LocalDate.of(2026, 7, 11);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(18, 0));
        MatchRangeProjection delayed = mockGame("20260711LGDB0", today, LocalTime.of(18, 30), "LG", "DB", "DELAYED");
        MatchRangeProjection inProgress = mockGame("20260711SSKT0", today, LocalTime.of(18, 30), "SS", "KT", "INPROGRESS");

        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(today), anyList()))
                .thenReturn(List.of(delayed, inProgress));

        int sent = service.sendUpcomingGameReminders(now, 15, 45);

        assertThat(sent).isZero();
        verify(userRepository, never()).findActiveUserIdsByFavoriteTeamIds(any());
    }

    @Test
    void includesGamesStoredWithLegacyTeamCodes() {
        LocalDate today = LocalDate.of(2026, 7, 11);
        LocalDateTime now = LocalDateTime.of(today, LocalTime.of(18, 0));
        MatchRangeProjection game = mockGame("20260711WOOB0", today, LocalTime.of(18, 30), "OB", "WO", "SCHEDULED");

        when(gameRepository.findCanonicalRangeProjectionByGameDate(today, KboTeamCodePolicy.QUERYABLE_TEAM_CODES))
                .thenReturn(List.of(game));
        when(userRepository.findActiveUserIdsByFavoriteTeamIds(List.of("DB", "KH")))
                .thenReturn(List.of(101L));
        when(predictionRepository.findByGameId("20260711WOOB0")).thenReturn(List.of());

        int sent = service.sendUpcomingGameReminders(now, 15, 45);

        assertThat(sent).isEqualTo(1);
        verify(notificationService).createNotification(
                eq(101L),
                eq(Notification.NotificationType.PREDICTION_DEADLINE_REMINDER),
                eq("승부예측 마감 임박"),
                contains("KH vs DB (18:30)"),
                isNull());
    }

    private MatchRangeProjection mockGame(
            String gameId,
            LocalDate date,
            LocalTime startTime,
            String homeTeam,
            String awayTeam,
            String status) {
        MatchRangeProjection projection = mock(MatchRangeProjection.class);
        when(projection.getGameId()).thenReturn(gameId);
        when(projection.getGameDate()).thenReturn(date);
        when(projection.getStartTime()).thenReturn(startTime);
        when(projection.getHomeTeam()).thenReturn(homeTeam);
        when(projection.getAwayTeam()).thenReturn(awayTeam);
        when(projection.getGameStatus()).thenReturn(status);
        return projection;
    }
}
