package com.example.cheerboard.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.example.cheerboard.dto.CheerBattleRecapDto;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.repository.GameRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CheerBattleRecapServiceTest {

    @Mock
    private GameRepository gameRepository;

    @Mock
    private CheerBattleService cheerBattleService;

    @InjectMocks
    private CheerBattleRecapService service;

    @Test
    @DisplayName("더미 경기를 제외하고 총 투표수 내림차순으로 리캡과 공유 문구를 생성한다")
    void aggregatesVotesAndOrdersByTotalVotesDesc() {
        LocalDate date = LocalDate.of(2026, 7, 11);

        GameEntity gameA = new GameEntity();
        gameA.setGameId("G1");
        gameA.setGameDate(date);
        gameA.setStadium("잠실");
        gameA.setHomeTeam("LG");
        gameA.setAwayTeam("OB");
        gameA.setGameStatus("COMPLETED");
        gameA.setHomeScore(5);
        gameA.setAwayScore(3);
        gameA.setIsDummy(false);

        GameEntity gameB = new GameEntity();
        gameB.setGameId("G2");
        gameB.setGameDate(date);
        gameB.setStadium("사직");
        gameB.setHomeTeam("LT");
        gameB.setAwayTeam("SS");
        gameB.setGameStatus("IN_PROGRESS");
        gameB.setIsDummy(false);

        GameEntity dummy = new GameEntity();
        dummy.setGameId("DUMMY");
        dummy.setGameDate(date);
        dummy.setIsDummy(true);

        when(gameRepository.findByGameDate(date)).thenReturn(List.of(gameA, gameB, dummy));
        when(cheerBattleService.getGameStats("G1")).thenReturn(Map.of("LG", 100, "OB", 60));
        when(cheerBattleService.getGameStats("G2")).thenReturn(Map.of("LT", 250, "SS", 50));

        CheerBattleRecapDto recap = service.getRecap(date);

        assertThat(recap.totalVotesAcrossGames()).isEqualTo(460);
        assertThat(recap.games()).hasSize(2);
        assertThat(recap.games().get(0).gameId()).isEqualTo("G2");
        assertThat(recap.games().get(0).battleWinnerTeam()).isEqualTo("LT");
        assertThat(recap.games().get(1).homeVoteRate()).isEqualTo(62.5);
        assertThat(recap.games().get(1).shareText()).contains("LG 팬 화력 우세");
    }

    @Test
    @DisplayName("양 팀 투표수가 같거나 0표이면 battleWinnerTeam을 DRAW로 표시한다")
    void marksDrawWhenVotesAreTiedOrZero() {
        LocalDate date = LocalDate.of(2026, 7, 11);
        GameEntity game = new GameEntity();
        game.setGameId("G3");
        game.setGameDate(date);
        game.setHomeTeam("KT");
        game.setAwayTeam("NC");
        game.setIsDummy(false);

        when(gameRepository.findByGameDate(date)).thenReturn(List.of(game));
        when(cheerBattleService.getGameStats("G3")).thenReturn(Map.of("KT", 40, "NC", 40));

        CheerBattleRecapDto recap = service.getRecap(date);

        assertThat(recap.games()).hasSize(1);
        assertThat(recap.games().get(0).battleWinnerTeam()).isEqualTo("DRAW");
        assertThat(recap.games().get(0).homeVoteRate()).isEqualTo(50.0);
        assertThat(recap.games().get(0).shareText()).contains("50:50 접전");
    }

    @Test
    @DisplayName("해당 날짜에 경기가 없으면 빈 리캡을 반환한다")
    void returnsEmptyRecapWhenNoGames() {
        LocalDate date = LocalDate.of(2026, 7, 12);
        when(gameRepository.findByGameDate(date)).thenReturn(List.of());

        CheerBattleRecapDto recap = service.getRecap(date);

        assertThat(recap.totalVotesAcrossGames()).isZero();
        assertThat(recap.games()).isEmpty();
    }
}
