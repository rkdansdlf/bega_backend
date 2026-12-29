package com.example.mate.service;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.mate.dto.PendingReviewReminderDto;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.entity.PartyReview;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.PartyReviewRepository;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class PendingReviewReminderServiceTest {

    @Mock
    private PartyRepository partyRepository;
    @Mock
    private PartyApplicationRepository partyApplicationRepository;
    @Mock
    private PartyReviewRepository partyReviewRepository;
    @Mock
    private UserRepository userRepository;

    private PendingReviewReminderService service;

    @BeforeEach
    void setUp() {
        service = new PendingReviewReminderService(
                partyRepository,
                partyApplicationRepository,
                partyReviewRepository,
                userRepository);
    }

    @Test
    void getPendingReviews_filtersOutAlreadyReviewedAndSortsByLatestGameDate() {
        Long currentUserId = 10L;
        PartyApplication app1 = PartyApplication.builder().partyId(101L).applicantId(currentUserId).isApproved(true).build();
        PartyApplication app2 = PartyApplication.builder().partyId(102L).applicantId(currentUserId).isApproved(true).build();
        Party party1 = Party.builder()
                .id(101L)
                .hostId(20L)
                .stadium("잠실야구장")
                .gameDate(LocalDate.of(2026, 8, 10))
                .homeTeam("LG")
                .awayTeam("OB")
                .section("1루 응원석")
                .status(Party.PartyStatus.COMPLETED)
                .build();
        Party party2 = Party.builder()
                .id(102L)
                .hostId(21L)
                .stadium("고척스카이돔")
                .gameDate(LocalDate.of(2026, 8, 15))
                .homeTeam("WO")
                .awayTeam("HT")
                .section("외야 지정석")
                .status(Party.PartyStatus.COMPLETED)
                .build();
        PartyReview alreadyReviewed = PartyReview.builder()
                .partyId(101L)
                .reviewerId(currentUserId)
                .revieweeId(20L)
                .rating(5)
                .build();
        UserEntity host2 = UserEntity.builder().id(21L).handle("gocheok_host").name("고척호스트").build();

        given(partyApplicationRepository.findApprovedByApplicantIdAndPartyStatusIn(
                eq(currentUserId), eq(List.of(Party.PartyStatus.COMPLETED))))
                .willReturn(List.of(app1, app2));
        given(partyRepository.findByHostIdAndStatusIn(
                eq(currentUserId), eq(List.of(Party.PartyStatus.COMPLETED))))
                .willReturn(List.of());
        given(partyRepository.findByIdIn(anyCollection())).willReturn(List.of(party1, party2));
        given(partyReviewRepository.findByReviewerIdOrRevieweeId(currentUserId, currentUserId))
                .willReturn(List.of(alreadyReviewed));
        given(userRepository.findAllById(anyCollection())).willReturn(List.of(host2));

        PendingReviewReminderDto result = service.getPendingReviews(currentUserId, 5);

        assertThat(result.totalPendingCount()).isEqualTo(1);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).partyId()).isEqualTo(102L);
        assertThat(result.items().get(0).revieweeHandle()).isEqualTo("gocheok_host");
        assertThat(result.items().get(0).revieweeRole()).isEqualTo("HOST");
    }

    @Test
    void getPendingReviews_includesHostedPartyParticipantsAndAppliesLimit() {
        Long hostId = 30L;
        Party hostedParty = Party.builder()
                .id(201L)
                .hostId(hostId)
                .stadium("사직야구장")
                .gameDate(LocalDate.of(2026, 9, 1))
                .homeTeam("LT")
                .awayTeam("SS")
                .section("중앙탁자석")
                .status(Party.PartyStatus.COMPLETED)
                .build();
        PartyApplication guest1 = PartyApplication.builder().partyId(201L).applicantId(31L).isApproved(true).build();
        PartyApplication guest2 = PartyApplication.builder().partyId(201L).applicantId(32L).isApproved(true).build();
        UserEntity u1 = UserEntity.builder().id(31L).handle("guest_one").name("게스트1").build();
        UserEntity u2 = UserEntity.builder().id(32L).handle("guest_two").name("게스트2").build();

        given(partyApplicationRepository.findApprovedByApplicantIdAndPartyStatusIn(
                eq(hostId), eq(List.of(Party.PartyStatus.COMPLETED))))
                .willReturn(List.of());
        given(partyRepository.findByHostIdAndStatusIn(
                eq(hostId), eq(List.of(Party.PartyStatus.COMPLETED))))
                .willReturn(List.of(hostedParty));
        given(partyApplicationRepository.findByPartyIdInAndIsApprovedTrue(eq(List.of(201L))))
                .willReturn(List.of(guest1, guest2));
        given(partyReviewRepository.findByReviewerIdOrRevieweeId(hostId, hostId))
                .willReturn(List.of());
        given(userRepository.findAllById(anyCollection())).willReturn(List.of(u1, u2));

        PendingReviewReminderDto result = service.getPendingReviews(hostId, 1);

        assertThat(result.totalPendingCount()).isEqualTo(2);
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).revieweeRole()).isEqualTo("PARTICIPANT");
        assertThat(result.items().get(0).myRole()).isEqualTo("HOST");
    }

    @Test
    void getPendingReviews_returnsEmptyWhenNoCompletedPartiesExist() {
        Long userId = 40L;
        given(partyApplicationRepository.findApprovedByApplicantIdAndPartyStatusIn(
                eq(userId), eq(List.of(Party.PartyStatus.COMPLETED))))
                .willReturn(List.of());
        given(partyRepository.findByHostIdAndStatusIn(
                eq(userId), eq(List.of(Party.PartyStatus.COMPLETED))))
                .willReturn(List.of());
        given(partyReviewRepository.findByReviewerIdOrRevieweeId(userId, userId))
                .willReturn(List.of());

        PendingReviewReminderDto result = service.getPendingReviews(userId, 5);

        assertThat(result.totalPendingCount()).isZero();
        assertThat(result.items()).isEmpty();
    }
}
