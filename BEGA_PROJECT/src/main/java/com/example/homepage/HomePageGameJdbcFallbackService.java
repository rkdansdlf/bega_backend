package com.example.homepage;

import com.example.kbo.repository.MatchRangeProjection;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 홈 화면 일자별 경기 조회 JDBC 폴백 서비스
 */
@Service
public class HomePageGameJdbcFallbackService {

    private final DataSource stadiumDataSource;

    public HomePageGameJdbcFallbackService(@Qualifier("stadiumDataSource") DataSource stadiumDataSource) {
        this.stadiumDataSource = stadiumDataSource;
    }

    List<MatchRangeProjection> findGameProjectionsByDateWithJdbc(LocalDate date) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(stadiumDataSource);
        return jdbcTemplate.query(
                """
                        SELECT
                          g.game_id,
                          g.game_date,
                          g.stadium,
                          g.home_team,
                          g.away_team,
                          g.home_score,
                          g.away_score,
                          g.is_dummy,
                          g.home_pitcher,
                          g.away_pitcher,
                          g.season_id,
                          g.game_status,
                          gm.start_time
                        FROM game g
                        LEFT JOIN game_metadata gm ON gm.game_id = g.game_id
                        WHERE g.game_date = ?
                          AND g.is_dummy IS NOT TRUE
                          AND g.game_id NOT LIKE 'MOCK%'
                        ORDER BY g.game_id
                        """,
                (rs, rowNum) -> new JdbcMatchRangeProjection(
                        rs.getString("game_id"),
                        rs.getDate("game_date") == null ? null : rs.getDate("game_date").toLocalDate(),
                        rs.getString("stadium"),
                        rs.getString("home_team"),
                        rs.getString("away_team"),
                        (Integer) rs.getObject("home_score"),
                        (Integer) rs.getObject("away_score"),
                        (Boolean) rs.getObject("is_dummy"),
                        rs.getString("home_pitcher"),
                        rs.getString("away_pitcher"),
                        (Integer) rs.getObject("season_id"),
                        null,
                        null,
                        rs.getString("game_status"),
                        rs.getObject("start_time", LocalTime.class)),
                Date.valueOf(date));
    }

    private record JdbcMatchRangeProjection(
            String gameId,
            LocalDate gameDate,
            String stadium,
            String homeTeam,
            String awayTeam,
            Integer homeScore,
            Integer awayScore,
            Boolean isDummy,
            String homePitcher,
            String awayPitcher,
            Integer seasonId,
            Integer rawLeagueTypeCode,
            Integer seriesGameNo,
            String gameStatus,
            LocalTime startTime) implements MatchRangeProjection {

        @Override
        public String getGameId() {
            return gameId;
        }

        @Override
        public LocalDate getGameDate() {
            return gameDate;
        }

        @Override
        public String getStadium() {
            return stadium;
        }

        @Override
        public String getHomeTeam() {
            return homeTeam;
        }

        @Override
        public String getAwayTeam() {
            return awayTeam;
        }

        @Override
        public Integer getHomeScore() {
            return homeScore;
        }

        @Override
        public Integer getAwayScore() {
            return awayScore;
        }

        @Override
        public Boolean getIsDummy() {
            return isDummy;
        }

        @Override
        public String getHomePitcher() {
            return homePitcher;
        }

        @Override
        public String getAwayPitcher() {
            return awayPitcher;
        }

        @Override
        public Integer getSeasonId() {
            return seasonId;
        }

        @Override
        public Integer getRawLeagueTypeCode() {
            return rawLeagueTypeCode;
        }

        @Override
        public Integer getSeriesGameNo() {
            return seriesGameNo;
        }

        @Override
        public String getGameStatus() {
            return gameStatus;
        }

        @Override
        public LocalTime getStartTime() {
            return startTime;
        }
    }
}
