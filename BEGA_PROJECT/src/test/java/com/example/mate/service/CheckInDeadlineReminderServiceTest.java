package com.example.mate.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.mate.entity.CheckInRecord;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.repository.CheckInRecordRepository;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.notification.entity.Notification;
import com.example.notification.repository.NotificationRepository;
import com.example.notification.service.NotificationService;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CheckInDeadlineReminderServiceTest {

    private static final LocalDate GAME_DATE = LocalDate.of(2026, 5, 1);
    private static final LocalDateTime NOW = LocalDateTime.of(GAME_DATE, LocalTime.of(17, 45));
    private static final Notification.NotificationType TYPE =
            Notification.NotificationType.CHECK_IN_DEADLINE_REMINDER;

    private final PartyRepository partyRepository = mock(PartyRepository.class);
    private final PartyApplicationRepository applicationRepository = mock(PartyApplicationRepository.class);
    private final CheckInRecordRepository checkInRecordRepository = mock(CheckInRecordRepository.class);
    private final NotificationRepository notificationRepository = mock(NotificationRepository.class);
    private final NotificationService notificationService = mock(NotificationService.class);
    private final GameRepository gameRepository = mock(GameRepository.class);
    private final CheckInDeadlineReminderService service = new CheckInDeadlineReminderService(
            partyRepository, applicationRepository, checkInRecordRepository,
            notificationRepository, notificationService, gameRepository);

    @BeforeEach
    void setUp() {
        when(applicationRepository.findByPartyIdAndIsApprovedTrue(10L)).thenReturn(List.of(
                PartyApplication.builder().applicantId(2L).isApproved(true).isRejected(false).build(),
                PartyApplication.builder().applicantId(3L).isApproved(true).isRejected(false).build()));
    }

    @Test
    void remindsHostAndApprovedMembersWhoHaveNotCheckedIn() {
        givenParty(Party.PartyStatus.MATCHED, LocalTime.of(18, 30));
        when(checkInRecordRepository.findByPartyId(10L))
                .thenReturn(List.of(CheckInRecord.builder().userId(3L).build()));

        assertThat(service.sendReminders(NOW, 10, 60)).isEqualTo(2);

        verify(notificationService).createNotification(eq(1L), eq(TYPE), anyString(), anyString(), eq(10L));
        verify(notificationService).createNotification(eq(2L), eq(TYPE), anyString(), anyString(), eq(10L));
        verify(notificationService, never())
                .createNotification(eq(3L), any(), anyString(), anyString(), anyLong());
    }

    @Test
    void doesNotRepeatAReminderForTheSameParty() {
        givenParty(Party.PartyStatus.MATCHED, LocalTime.of(18, 30));
        when(notificationRepository.existsByUserIdAndTypeAndRelatedId(anyLong(), eq(TYPE), eq(10L)))
                .thenReturn(true);

        assertThat(service.sendReminders(NOW, 10, 60)).isZero();
    }

    @Test
    void skipsPartiesOutsideTheLeadWindowOrAlreadyClosed() {
        givenParty(Party.PartyStatus.MATCHED, LocalTime.of(20, 0));
        assertThat(service.sendReminders(NOW, 10, 60)).isZero();

        givenParty(Party.PartyStatus.FAILED, LocalTime.of(18, 30));
        assertThat(service.sendReminders(NOW, 10, 60)).isZero();
    }

    @Test
    void skipsCalledOffGames() {
        givenParty(Party.PartyStatus.MATCHED, LocalTime.of(18, 30));
        MatchRangeProjection game = mock(MatchRangeProjection.class);
        when(game.getHomeTeam()).thenReturn("LG");
        when(game.getAwayTeam()).thenReturn("KT");
        when(game.getGameStatus()).thenReturn("CANCELLED");
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(GAME_DATE), any()))
                .thenReturn(List.of(game));

        assertThat(service.sendReminders(NOW, 10, 60)).isZero();
    }

    private void givenParty(Party.PartyStatus status, LocalTime gameTime) {
        when(partyRepository.findByGameDate(GAME_DATE)).thenReturn(List.of(Party.builder()
                .id(10L).hostId(1L).status(status).gameDate(GAME_DATE).gameTime(gameTime)
                .homeTeam("LG").awayTeam("KT").build()));
    }
}
