package com.example.kbo.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import com.example.kbo.entity.GameEntity;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;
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

    /** KST 기준 오늘/과거 날짜를 고정해 실행 시각과 DB 세션 타임존에 의존하지 않게 한다. */
    private static final LocalDate TODAY_KST = LocalDate.of(2026, 5, 20);
    private static final LocalDate PAST_DATE = LocalDate.of(2026, 5, 18);
    private static final int SEASON_YEAR = 2026;
    private static final List<String> ALL_IDS = List.of(
            "SYNTHETIC-COMPLETED",
            "SYNTHETIC-DRAW",
            "SYNTHETIC-LIVE",
            "SYNTHETIC-SCHEDULED",
            "SYNTHETIC-CANCELLED",
            "SYNTHETIC-POSTPONED",
            "SYNTHETIC-UNRESOLVED");

    @Test
    void onlyCompletedAndDrawGamesContributeToPredictionStatsAndRankings() {
        seedGames();

        assertThat(gameRepository.findPredictionStatsGameSummaries(ALL_IDS, List.of("LG", "KT"), TODAY_KST))
                .extracting(PredictionStatsGameProjection::getGameId)
                .containsExactlyInAnyOrder("SYNTHETIC-COMPLETED", "SYNTHETIC-DRAW");

        List<Object[]> fastRankings = gameRepository.findTeamRankingsBySeasonFast(
                SEASON_YEAR,
                LocalDate.of(SEASON_YEAR, 1, 1),
                LocalDate.of(SEASON_YEAR + 1, 1, 1),
                TODAY_KST);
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
                SEASON_YEAR,
                LocalDate.of(SEASON_YEAR, 1, 1),
                LocalDate.of(SEASON_YEAR + 1, 1, 1),
                TODAY_KST);
        long lgRecentCount = recentForm.stream().filter(row -> "LG".equals(row[0])).count();
        assertThat(lgRecentCount).isEqualTo(2L);
    }

    @Test
    void todayKstParameterDecidesWhenScheduledGamesBecomePastResults() {
        seedGames();

        // 경기일(2026-05-20)이 KST 오늘과 같으면 SCHEDULED 0:0 경기는 아직 결과가 아니다.
        assertThat(gameRepository.findPredictionStatsGameSummaries(ALL_IDS, List.of("LG", "KT"), TODAY_KST))
                .extracting(PredictionStatsGameProjection::getGameId)
                .doesNotContain("SYNTHETIC-SCHEDULED");

        // KST 날짜가 하루 넘어가면 같은 경기가 지난 경기로 취급된다. (DB 세션 날짜가 아닌 바인딩 값을 사용한다는 증거)
        assertThat(gameRepository.findPredictionStatsGameSummaries(ALL_IDS, List.of("LG", "KT"), TODAY_KST.plusDays(1)))
                .extracting(PredictionStatsGameProjection::getGameId)
                .contains("SYNTHETIC-SCHEDULED")
                .doesNotContain("SYNTHETIC-LIVE", "SYNTHETIC-CANCELLED", "SYNTHETIC-POSTPONED", "SYNTHETIC-UNRESOLVED");
    }

    @Test
    void looksUpCanonicalGameWinnersForAFullStatsBatch() {
        List<String> gameIds = IntStream.rangeClosed(1, 500)
                .mapToObj(index -> "SYNTHETIC-" + index)
                .toList();
        entityManager.persist(GameEntity.builder().gameId(gameIds.getFirst())
                .gameDate(LocalDate.of(2026, 4, 1)).homeTeam("LG").awayTeam("KT")
                .homeScore(3).awayScore(1).gameStatus("COMPLETED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId(gameIds.getLast())
                .gameDate(LocalDate.of(2026, 4, 1)).homeTeam("LG").awayTeam("KT")
                .homeScore(1).awayScore(1).gameStatus("COMPLETED").isDummy(false).build());
        entityManager.flush();
        entityManager.clear();

        assertThat(gameRepository.findPredictionStatsGameSummaries(gameIds, List.of("LG", "KT"), TODAY_KST))
                .extracting(PredictionStatsGameProjection::getGameId, PredictionStatsGameProjection::getWinner)
                .containsExactlyInAnyOrder(
                        tuple(gameIds.getFirst(), "home"),
                        tuple(gameIds.getLast(), "draw"));
    }

    private void seedGames() {
        // ANSI SQL 만 사용한다 (H2 PostgreSQL 모드 / PostgreSQL 공통). H2 전용 MERGE ... KEY 는 쓰지 않는다.
        entityManager.createNativeQuery(
                "CREATE TABLE IF NOT EXISTS kbo_seasons ("
                        + "season_id INT PRIMARY KEY, "
                        + "season_year INT NOT NULL, "
                        + "league_type_code INT NOT NULL)")
                .executeUpdate();
        entityManager.createNativeQuery("DELETE FROM kbo_seasons WHERE season_id = 260")
                .executeUpdate();
        entityManager.createNativeQuery(
                "INSERT INTO kbo_seasons (season_id, season_year, league_type_code) VALUES (260, :yr, 0)")
                .setParameter("yr", SEASON_YEAR)
                .executeUpdate();

        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-COMPLETED")
                .seasonId(260).gameDate(PAST_DATE).homeTeam("LG").awayTeam("KT")
                .homeScore(4).awayScore(1).gameStatus("COMPLETED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-DRAW")
                .seasonId(260).gameDate(PAST_DATE).homeTeam("LG").awayTeam("KT")
                .homeScore(2).awayScore(2).gameStatus("DRAW").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-LIVE")
                .seasonId(260).gameDate(TODAY_KST).homeTeam("LG").awayTeam("KT")
                .homeScore(3).awayScore(1).gameStatus("LIVE").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-SCHEDULED")
                .seasonId(260).gameDate(TODAY_KST).homeTeam("LG").awayTeam("KT")
                .homeScore(0).awayScore(0).gameStatus("SCHEDULED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-CANCELLED")
                .seasonId(260).gameDate(PAST_DATE).homeTeam("LG").awayTeam("KT")
                .homeScore(0).awayScore(0).gameStatus("CANCELLED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-POSTPONED")
                .seasonId(260).gameDate(PAST_DATE).homeTeam("LG").awayTeam("KT")
                .homeScore(0).awayScore(0).gameStatus("POSTPONED").isDummy(false).build());
        entityManager.persist(GameEntity.builder().gameId("SYNTHETIC-UNRESOLVED")
                .seasonId(260).gameDate(PAST_DATE).homeTeam("LG").awayTeam("KT")
                .homeScore(0).awayScore(0).gameStatus("UNRESOLVED_MISSING").isDummy(false).build());
        entityManager.flush();
        entityManager.clear();
    }
}
