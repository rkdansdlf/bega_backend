package com.example.kbo.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.kbo.entity.GameEntity;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

@DataJpaTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:prediction_stats_game_status;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false"
})
class PredictionStatsGameStatusIntegrationTest {
    @Autowired EntityManager entityManager;
    @Autowired GameRepository gameRepository;

    @Test
    void onlyCompletedAndDrawGamesContributeToPredictionStatsAndRankings() {
        LocalDate pastDate = LocalDate.now().minusDays(2);
        LocalDate today = LocalDate.now();
        int seasonYear = pastDate.getYear();

        entityManager.createNativeQuery(
                "CREATE TABLE IF NOT EXISTS kbo_seasons ("
                        + "season_id INT PRIMARY KEY, "
                        + "season_year INT NOT NULL, "
                        + "league_type_code INT NOT NULL)")
                .executeUpdate();
        entityManager.createNativeQuery(
                "MERGE INTO kbo_seasons (season_id, season_year, league_type_code) KEY (season_id) VALUES (260, :yr, 0)")
                .setParameter("yr", seasonYear)
                .executeUpdate();

        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-COMPLETED")
                .seasonId(260).gameDate(pastDate).homeTeam("LG").awayTeam("KT")
                .homeScore(4).awayScore(1).gameStatus("COMPLETED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-DRAW")
                .seasonId(260).gameDate(pastDate).homeTeam("LG").awayTeam("KT")
                .homeScore(2).awayScore(2).gameStatus("DRAW").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-LIVE")
                .seasonId(260).gameDate(today).homeTeam("LG").awayTeam("KT")
                .homeScore(3).awayScore(1).gameStatus("LIVE").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-SCHEDULED")
                .seasonId(260).gameDate(today).homeTeam("LG").awayTeam("KT")
                .homeScore(0).awayScore(0).gameStatus("SCHEDULED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-CANCELLED")
                .seasonId(260).gameDate(pastDate).homeTeam("LG").awayTeam("KT")
                .homeScore(0).awayScore(0).gameStatus("CANCELLED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-POSTPONED")
                .seasonId(260).gameDate(pastDate).homeTeam("LG").awayTeam("KT")
                .homeScore(0).awayScore(0).gameStatus("POSTPONED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-UNRESOLVED")
                .seasonId(260).gameDate(pastDate).homeTeam("LG").awayTeam("KT")
                .homeScore(0).awayScore(0).gameStatus("UNRESOLVED_MISSING").isDummy(false).build());
        entityManager.flush();
        entityManager.clear();

        List<String> allIds = List.of(
                "SYNTHETIC-COMPLETED",
                "SYNTHETIC-DRAW",
                "SYNTHETIC-LIVE",
                "SYNTHETIC-SCHEDULED",
                "SYNTHETIC-CANCELLED",
                "SYNTHETIC-POSTPONED",
                "SYNTHETIC-UNRESOLVED");

        assertThat(gameRepository.findPredictionStatsGameSummaries(allIds, List.of("LG", "KT")))
                .extracting(PredictionStatsGameProjection::getGameId)
                .containsExactlyInAnyOrder("SYNTHETIC-COMPLETED", "SYNTHETIC-DRAW");

        List<Object[]> fastRankings = gameRepository.findTeamRankingsBySeasonFast(
                seasonYear,
                LocalDate.of(seasonYear, 1, 1),
                LocalDate.of(seasonYear + 1, 1, 1));
        assertThat(fastRankings).hasSize(2);
        Object[] lgRow = fastRankings.stream()
                .filter(row -> "LG".equals(row[1]))
                .findFirst()
                .orElseThrow();
        assertThat(((Number) lgRow[3]).intValue()).isEqualTo(1); // wins
        assertThat(((Number) lgRow[4]).intValue()).isEqualTo(0); // losses
        assertThat(((Number) lgRow[5]).intValue()).isEqualTo(1); // draws
        assertThat(((Number) lgRow[7]).intValue()).isEqualTo(2); // games_played

        List<Object[]> recentForm = gameRepository.findRecentFormBySeasonAndTeams(
                seasonYear,
                LocalDate.of(seasonYear, 1, 1),
                LocalDate.of(seasonYear + 1, 1, 1));
        long lgRecentCount = recentForm.stream().filter(row -> "LG".equals(row[0])).count();
        assertThat(lgRecentCount).isEqualTo(2L);
    }
}
