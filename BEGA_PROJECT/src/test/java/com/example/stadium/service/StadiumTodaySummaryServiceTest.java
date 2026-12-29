package com.example.stadium.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.validation.BaseballDataIntegrityGuard;
import com.example.kbo.validation.ManualBaseballDataRequest;
import com.example.mate.dto.PartyDTO;
import com.example.mate.entity.Party;
import com.example.mate.service.PartyService;
import com.example.stadium.dto.StadiumTodaySummaryDto;
import com.example.stadium.entity.Stadium;
import com.example.stadium.exception.StadiumNotFoundException;
import com.example.stadium.repository.StadiumRepository;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;

class StadiumTodaySummaryServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 5, 1);
    private static final LocalDateTime NOW = LocalDateTime.of(TODAY, LocalTime.of(12, 0));

    private final StadiumRepository stadiumRepository = mock(StadiumRepository.class);
    private final GameRepository gameRepository = mock(GameRepository.class);
    private final BaseballDataIntegrityGuard guard = mock(BaseballDataIntegrityGuard.class);
    private final PartyService partyService = mock(PartyService.class);
    private final StadiumTodaySummaryService service =
            new StadiumTodaySummaryService(stadiumRepository, gameRepository, guard, partyService);

    @BeforeEach
    void setUp() {
        when(stadiumRepository.findById("JAMSIL")).thenReturn(Optional.of(
                Stadium.builder().stadiumId("JAMSIL").stadiumName("잠실야구장").build()));
        givenParties();
    }

    @Test
    void returnsOnlyGamesAndOpenPartiesOfTheStadium() {
        givenGames(game("g1", "잠실"), game("g2", "대구"));
        givenParties(
                party(1L, "서울잠실야구장", LocalTime.of(18, 30), 2),
                party(2L, "대구", LocalTime.of(18, 30), 2),
                party(3L, "잠실", LocalTime.of(11, 0), 2),
                party(4L, "잠실", LocalTime.of(18, 30), 4));

        StadiumTodaySummaryDto summary = service.getTodaySummary("JAMSIL", null, NOW);

        assertThat(summary.games()).extracting(StadiumTodaySummaryDto.Game::gameId).containsExactly("g1");
        assertThat(summary.parties()).extracting(StadiumTodaySummaryDto.RecruitingParty::id).containsExactly(1L);
        assertThat(summary.recruitingPartyCount()).isEqualTo(1);
        assertThat(summary.manualDataRequest()).isNull();
    }

    @Test
    void reportsManualDataRequestInsteadOfGuessingBrokenGames() {
        MatchRangeProjection broken = game("g1", null);
        givenGames(broken);
        ManualBaseballDataRequest request =
                new ManualBaseballDataRequest("stadium.today", List.of(), "stadium required", true);
        when(guard.findMatchProjectionManualDataRequest("stadium.today", broken)).thenReturn(request);

        StadiumTodaySummaryDto summary = service.getTodaySummary("JAMSIL", null, NOW);

        assertThat(summary.games()).isEmpty();
        assertThat(summary.manualDataRequest()).isEqualTo(request);
    }

    @Test
    void rejectsUnknownStadium() {
        when(stadiumRepository.findById("NONE")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.getTodaySummary("NONE", null, NOW))
                .isInstanceOf(StadiumNotFoundException.class);
    }

    private void givenGames(MatchRangeProjection... games) {
        when(gameRepository.findCanonicalRangeProjectionByGameDate(eq(TODAY), any())).thenReturn(List.of(games));
    }

    private void givenParties(PartyDTO.PublicResponse... parties) {
        when(partyService.getAllParties(
                isNull(), isNull(), eq(TODAY), isNull(), any(), eq(Party.PartyStatus.PENDING), isNull()))
                .thenReturn(new PageImpl<>(List.of(parties)));
    }

    private MatchRangeProjection game(String id, String stadium) {
        MatchRangeProjection game = mock(MatchRangeProjection.class);
        when(game.getGameId()).thenReturn(id);
        when(game.getStadium()).thenReturn(stadium);
        return game;
    }

    private PartyDTO.PublicResponse party(Long id, String stadium, LocalTime time, int current) {
        return PartyDTO.PublicResponse.builder()
                .id(id).stadium(stadium).gameTime(time).currentParticipants(current).maxParticipants(4).build();
    }
}
