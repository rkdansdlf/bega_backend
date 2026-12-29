package com.example.mate.service;

import com.example.mate.dto.PartyFavoriteSummaryDto;
import com.example.mate.entity.Party;
import com.example.mate.entity.Party.PartyStatus;
import com.example.mate.entity.UserPartyFavorite;
import com.example.mate.repository.PartyRepository;
import com.example.mate.repository.UserPartyFavoriteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PartyFavoriteSummaryServiceTest {

    @Mock
    private UserPartyFavoriteRepository favoriteRepository;

    @Mock
    private PartyRepository partyRepository;

    @InjectMocks
    private PartyFavoriteSummaryService service;

    @Test
    void returnsEmptySummaryWhenNoFavorites() {
        when(favoriteRepository.findByUserId(1L)).thenReturn(List.of());

        PartyFavoriteSummaryDto summary = service.getFavoriteSummary(1L, false, 3, 20, LocalDate.of(2026, 4, 10));

        assertThat(summary.totalFavoriteCount()).isZero();
        assertThat(summary.closingSoonCount()).isZero();
        assertThat(summary.items()).isEmpty();
    }

    @Test
    void marksUpcomingOrOneSeatLeftPartiesAsClosingSoonAndExcludesPastGames() {
        LocalDate today = LocalDate.of(2026, 4, 10);
        Party urgent = buildParty(101L, today.plusDays(1), PartyStatus.PENDING, 2, 4);
        Party lastSeat = buildParty(102L, today.plusDays(10), PartyStatus.PENDING, 3, 4);
        Party regular = buildParty(103L, today.plusDays(10), PartyStatus.PENDING, 1, 4);
        Party past = buildParty(104L, today.minusDays(1), PartyStatus.PENDING, 2, 4);

        when(favoriteRepository.findByUserId(1L)).thenReturn(List.of(
                new UserPartyFavorite(1L, 101L),
                new UserPartyFavorite(1L, 102L),
                new UserPartyFavorite(1L, 103L),
                new UserPartyFavorite(1L, 104L)
        ));
        when(partyRepository.findAllById(List.of(101L, 102L, 103L, 104L)))
                .thenReturn(List.of(urgent, lastSeat, regular, past));

        PartyFavoriteSummaryDto summary = service.getFavoriteSummary(1L, true, 3, 20, today);

        assertThat(summary.totalFavoriteCount()).isEqualTo(3);
        assertThat(summary.closingSoonCount()).isEqualTo(2);
        assertThat(summary.remainingSeatTotal()).isEqualTo(6);
        assertThat(summary.items()).extracting(PartyFavoriteSummaryDto.PartyFavoriteItemDto::partyId)
                .containsExactly(101L, 102L);
    }

    private Party buildParty(Long id, LocalDate date, PartyStatus status, int current, int max) {
        return Party.builder()
                .id(id)
                .homeTeam("LG")
                .awayTeam("OB")
                .stadium("잠실야구장")
                .section("레드석")
                .gameDate(date)
                .gameTime(LocalTime.of(18, 30))
                .status(status)
                .currentParticipants(current)
                .maxParticipants(max)
                .ticketPrice(20000)
                .build();
    }
}
