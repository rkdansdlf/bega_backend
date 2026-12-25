package com.example.homepage;

import com.example.kbo.repository.GameRepository;
import com.example.kbo.util.KstDates;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 홈 화면 시즌 팀 순위 및 최근 전적 조회 서비스
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class HomePageTeamRankingService {

    private final GameRepository gameRepository;

    @Transactional(readOnly = true, transactionManager = "kboGameTransactionManager")
    public List<HomePageTeamRankingDto> getTeamRankings(int seasonYear, Clock clock) {
        LocalDate seasonStart = LocalDate.of(seasonYear, 1, 1);
        LocalDate nextSeasonStart = LocalDate.of(seasonYear + 1, 1, 1);
        LocalDate todayKst = KstDates.today(clock);
        long fastStartedAt = System.nanoTime();
        List<Object[]> results = gameRepository.findTeamRankingsBySeasonFast(
                seasonYear,
                seasonStart,
                nextSeasonStart,
                todayKst);
        logTeamRankingQueryCompleted(seasonYear, "fast", results.size(), fastStartedAt);
        if (results.isEmpty()) {
            long legacyStartedAt = System.nanoTime();
            results = gameRepository.findTeamRankingsBySeasonFallback(seasonYear, todayKst);
            logTeamRankingQueryCompleted(seasonYear, "legacy", results.size(), legacyStartedAt);
        }

        Map<String, List<String>> recentFormByTeam = fetchRecentFormByTeam(seasonYear, seasonStart, nextSeasonStart, todayKst);

        return results.stream()
                .map(row -> {
                    String teamId = (String) row[1];
                    return HomePageTeamRankingDto.builder()
                            .rank(((Number) row[0]).intValue()) // season_rank (bigint)
                            .teamId(teamId) // team_id
                            .teamName((String) row[2]) // team_name
                            .wins(((Number) row[3]).intValue()) // wins (bigint)
                            .losses(((Number) row[4]).intValue()) // losses (bigint)
                            .draws(((Number) row[5]).intValue()) // draws (bigint)
                            .winRate(row[6].toString()) // win_pct (numeric)
                            .games(((Number) row[7]).intValue()) // games_played (bigint)
                            .gamesBehind(row[8] == null ? null : ((Number) row[8]).doubleValue()) // games_behind (numeric)
                            .recentForm(recentFormByTeam.getOrDefault(teamId, List.of()))
                            .build();
                })
                .collect(Collectors.toList());
    }

    private Map<String, List<String>> fetchRecentFormByTeam(
            int seasonYear, LocalDate seasonStart, LocalDate nextSeasonStart, LocalDate todayKst) {
        List<Object[]> rows = gameRepository.findRecentFormBySeasonAndTeams(
                seasonYear, seasonStart, nextSeasonStart, todayKst);
        Map<String, List<String>> recentFormByTeam = new LinkedHashMap<>();
        for (Object[] row : rows) {
            String teamId = (String) row[0];
            String result = (String) row[2];
            recentFormByTeam.computeIfAbsent(teamId, key -> new ArrayList<>()).add(result);
        }
        return recentFormByTeam;
    }

    private void logTeamRankingQueryCompleted(int seasonYear, String source, int rankingCount, long startedAtNanos) {
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
        if (elapsedMs >= 500L) {
            log.warn(
                    "event=home_team_rankings_query_completed seasonYear={} source={} rankingCount={} elapsedMs={}",
                    seasonYear,
                    source,
                    rankingCount,
                    elapsedMs);
            return;
        }
        log.info(
                "event=home_team_rankings_query_completed seasonYear={} source={} rankingCount={} elapsedMs={}",
                seasonYear,
                source,
                rankingCount,
                elapsedMs);
    }
}
