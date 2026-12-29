package com.example.mate.service;

import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.util.KboTeamCodePolicy;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.mate.entity.CheckInRecord;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.repository.CheckInRecordRepository;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.notification.entity.Notification;
import com.example.notification.repository.NotificationRepository;
import com.example.notification.service.NotificationService;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 경기 당일 시작이 임박한 파티의 미체크인 참여자(호스트 포함)에게 파티당 1회 체크인 알림을 보낸다.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CheckInDeadlineReminderService {

    static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("HH:mm");
    private static final Set<Party.PartyStatus> REMINDABLE_STATUSES =
            Set.of(Party.PartyStatus.PENDING, Party.PartyStatus.MATCHED);
    private static final Set<String> CALLED_OFF_STATUSES = Set.of("CANCELLED", "CANCEL", "POSTPONED");

    private final PartyRepository partyRepository;
    private final PartyApplicationRepository applicationRepository;
    private final CheckInRecordRepository checkInRecordRepository;
    private final NotificationRepository notificationRepository;
    private final NotificationService notificationService;
    private final GameRepository gameRepository;

    public int sendReminders(int minLeadMinutes, int maxLeadMinutes) {
        return sendReminders(LocalDateTime.now(SEOUL_ZONE), minLeadMinutes, maxLeadMinutes);
    }

    int sendReminders(LocalDateTime now, int minLeadMinutes, int maxLeadMinutes) {
        List<Party> dueParties = partyRepository.findByGameDate(now.toLocalDate()).stream()
                .filter(party -> isDue(party, now, minLeadMinutes, maxLeadMinutes))
                .toList();
        if (dueParties.isEmpty()) {
            return 0;
        }

        List<MatchRangeProjection> games = gameRepository.findCanonicalRangeProjectionByGameDate(
                now.toLocalDate(), KboTeamCodePolicy.QUERYABLE_TEAM_CODES);

        int sentCount = 0;
        for (Party party : dueParties) {
            if (isCalledOff(party, games)) {
                continue;
            }
            sentCount += remindParty(party);
        }
        return sentCount;
    }

    private boolean isDue(Party party, LocalDateTime now, int minLeadMinutes, int maxLeadMinutes) {
        if (party.getGameTime() == null || !REMINDABLE_STATUSES.contains(party.getStatus())) {
            return false;
        }
        long minutesLeft = Duration.between(now, LocalDateTime.of(party.getGameDate(), party.getGameTime()))
                .toMinutes();
        return minutesLeft >= minLeadMinutes && minutesLeft <= maxLeadMinutes;
    }

    /** 같은 대진의 경기가 모두 취소·연기된 경우에만 건너뛴다. 경기를 못 찾으면 파티 정보를 따른다. */
    private boolean isCalledOff(Party party, List<MatchRangeProjection> games) {
        String home = TeamCodeNormalizer.normalize(party.getHomeTeam());
        String away = TeamCodeNormalizer.normalize(party.getAwayTeam());
        List<MatchRangeProjection> matches = games.stream()
                .filter(game -> Objects.equals(home, TeamCodeNormalizer.normalize(game.getHomeTeam()))
                        && Objects.equals(away, TeamCodeNormalizer.normalize(game.getAwayTeam())))
                .toList();
        return !matches.isEmpty() && matches.stream()
                .allMatch(game -> game.getGameStatus() != null
                        && CALLED_OFF_STATUSES.contains(game.getGameStatus().trim().toUpperCase(Locale.ROOT)));
    }

    private int remindParty(Party party) {
        List<PartyApplication> approved = applicationRepository.findByPartyIdAndIsApprovedTrue(party.getId())
                .stream()
                .filter(application -> !Boolean.TRUE.equals(application.getIsRejected()))
                .toList();
        if (approved.isEmpty()) {
            return 0;
        }

        Set<Long> recipients = new LinkedHashSet<>();
        recipients.add(party.getHostId());
        approved.forEach(application -> recipients.add(application.getApplicantId()));
        recipients.remove(null);
        recipients.removeAll(checkInRecordRepository.findByPartyId(party.getId()).stream()
                .map(CheckInRecord::getUserId)
                .collect(Collectors.toSet()));

        int sentCount = 0;
        for (Long userId : recipients) {
            if (notificationRepository.existsByUserIdAndTypeAndRelatedId(
                    userId, Notification.NotificationType.CHECK_IN_DEADLINE_REMINDER, party.getId())) {
                continue;
            }
            String guide = userId.equals(party.getHostId())
                    ? "체크인 QR 또는 코드를 발급해 참여자와 체크인해주세요."
                    : "호스트의 QR 또는 4자리 코드로 체크인해주세요.";
            try {
                notificationService.createNotification(
                        userId,
                        Notification.NotificationType.CHECK_IN_DEADLINE_REMINDER,
                        "체크인 마감 임박",
                        String.format("%s 경기가 곧 시작됩니다. %s",
                                party.getGameTime().format(TIME_FORMATTER), guide),
                        party.getId());
                sentCount++;
            } catch (RuntimeException e) {
                log.warn("Failed to send check-in reminder: partyId={}, userId={}", party.getId(), userId, e);
            }
        }
        return sentCount;
    }
}
