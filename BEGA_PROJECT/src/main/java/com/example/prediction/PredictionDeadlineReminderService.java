package com.example.prediction;

import com.example.auth.repository.UserRepository;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.notification.entity.Notification;
import com.example.notification.repository.NotificationRepository;
import com.example.notification.service.NotificationService;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 경기 시작 전 미투표 응원팀 팬에게 승부예측 마감 임박 알림을 1일 1회 발송한다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PredictionDeadlineReminderService {

    static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");
    private static final Set<String> NON_VOTABLE_STATUSES = Set.of(
            "LIVE", "IN_PROGRESS", "INPROGRESS", "PLAYING", "DELAYED", "SUSPENDED", "CANCELLED", "POSTPONED",
            "COMPLETED", "DRAW", "FINAL", "FINISHED", "DONE", "END", "E", "F");

    private final GameRepository gameRepository;
    private final PredictionRepository predictionRepository;
    private final UserRepository userRepository;
    private final NotificationRepository notificationRepository;
    private final NotificationService notificationService;

    public int sendUpcomingGameReminders(int minLeadMinutes, int maxLeadMinutes) {
        return sendUpcomingGameReminders(LocalDateTime.now(SEOUL_ZONE), minLeadMinutes, maxLeadMinutes);
    }

    int sendUpcomingGameReminders(LocalDateTime now, int minLeadMinutes, int maxLeadMinutes) {
        LocalDate today = now.toLocalDate();
        LocalDateTime startOfDay = today.atStartOfDay();
        List<MatchRangeProjection> todayGames =
                gameRepository.findCanonicalRangeProjectionByGameDate(
                        today, KboTeamCodePolicy.QUERYABLE_TEAM_CODES);
        if (todayGames == null || todayGames.isEmpty()) {
            return 0;
        }

        int sentCount = 0;
        Set<Long> notifiedInRun = new HashSet<>();

        for (MatchRangeProjection game : todayGames) {
            if (!isEligibleForReminder(game, now, minLeadMinutes, maxLeadMinutes)) {
                continue;
            }

            String homeTeam = TeamCodeNormalizer.normalize(game.getHomeTeam());
            String awayTeam = TeamCodeNormalizer.normalize(game.getAwayTeam());
            List<String> teams = List.of(homeTeam, awayTeam);
            List<Long> candidateUserIds = userRepository.findActiveUserIdsByFavoriteTeamIds(teams);
            if (candidateUserIds == null || candidateUserIds.isEmpty()) {
                continue;
            }

            Set<Long> votedUserIds = new HashSet<>();
            List<Prediction> existingPredictions = predictionRepository.findByGameId(game.getGameId());
            if (existingPredictions != null) {
                for (Prediction prediction : existingPredictions) {
                    if (prediction.getUserId() != null) {
                        votedUserIds.add(prediction.getUserId());
                    }
                }
            }

            long minutesLeft = Math.max(
                    1L,
                    Duration.between(now, LocalDateTime.of(today, game.getStartTime())).toMinutes());
            String title = "승부예측 마감 임박";
            String message = String.format(
                    "%s vs %s (%s) 경기 시작 약 %d분 전입니다. 마감 전 승부예측에 참여해보세요!",
                    awayTeam,
                    homeTeam,
                    game.getStartTime().format(TIME_FORMATTER),
                    minutesLeft);

            for (Long userId : candidateUserIds) {
                if (userId == null || votedUserIds.contains(userId) || notifiedInRun.contains(userId)) {
                    continue;
                }
                boolean alreadyNotifiedToday = notificationRepository.existsByUserIdAndTypeAndCreatedAtAfter(
                        userId,
                        Notification.NotificationType.PREDICTION_DEADLINE_REMINDER,
                        startOfDay);
                if (alreadyNotifiedToday) {
                    continue;
                }

                notificationService.createNotification(
                        userId,
                        Notification.NotificationType.PREDICTION_DEADLINE_REMINDER,
                        title,
                        message,
                        null);
                notifiedInRun.add(userId);
                sentCount++;
            }
        }

        return sentCount;
    }

    private boolean isEligibleForReminder(
            MatchRangeProjection game,
            LocalDateTime now,
            int minLeadMinutes,
            int maxLeadMinutes) {
        if (game == null || game.getGameId() == null || game.getStartTime() == null) {
            return false;
        }
        if (game.getHomeTeam() == null || game.getAwayTeam() == null) {
            return false;
        }
        if (game.getGameStatus() != null
                && NON_VOTABLE_STATUSES.contains(game.getGameStatus().trim().toUpperCase(Locale.ROOT))) {
            return false;
        }

        LocalTime startTime = game.getStartTime();
        LocalDateTime gameStart = LocalDateTime.of(now.toLocalDate(), startTime);
        long minutesUntilStart = Duration.between(now, gameStart).toMinutes();
        return minutesUntilStart >= minLeadMinutes && minutesUntilStart <= maxLeadMinutes;
    }
}
