package com.example.prediction;

import com.example.kbo.repository.GameRepository;
import com.example.kbo.repository.MatchRangeProjection;
import com.example.kbo.service.LeagueStageResolver;
import com.example.kbo.util.GameStatusResolver;
import com.example.kbo.util.KboTeamCodePolicy;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Component
public class PredictionMatchMapper {

    private static final List<String> QUERYABLE_TEAM_CODES = KboTeamCodePolicy.QUERYABLE_TEAM_CODES;
    private static final double SCHEDULED_WIN_PROBABILITY_MIN = 35.0;
    private static final double SCHEDULED_WIN_PROBABILITY_MAX = 65.0;
    private static final double HOME_FIELD_WIN_PROBABILITY_EDGE = 2.5;
    private static final double KNOWN_STARTER_WIN_PROBABILITY_EDGE = 3.5;

    private final GameRepository gameRepository;
    private final LeagueStageResolver leagueStageResolver;

    public PredictionMatchMapper(
            GameRepository gameRepository,
            LeagueStageResolver leagueStageResolver) {
        this.gameRepository = gameRepository;
        this.leagueStageResolver = leagueStageResolver;
    }

    public MatchDto toMatchDto(MatchRangeProjection match, Map<String, Integer> seriesGameNos) {
        Integer leagueTypeCode = leagueStageResolver.resolveEffectiveLeagueTypeCode(
                match.getRawLeagueTypeCode(),
                match.getGameDate(),
                match.getSeasonId(),
                match.getGameId());
        boolean hasKnownScore = match.getHomeScore() != null && match.getAwayScore() != null;
        String effectiveGameStatus = GameStatusResolver.resolveEffectiveStatus(
                match.getGameStatus(),
                match.getGameDate(),
                match.getStartTime(),
                match.getHomeScore(),
                match.getAwayScore(),
                hasKnownScore);
        Integer seriesGameNo = seriesGameNos != null ? seriesGameNos.get(match.getGameId()) : null;
        return MatchDto.builder()
                .gameId(match.getGameId())
                .gameDate(match.getGameDate())
                .homeTeam(com.example.kbo.util.TeamCodeNormalizer.normalize(match.getHomeTeam()))
                .awayTeam(com.example.kbo.util.TeamCodeNormalizer.normalize(match.getAwayTeam()))
                .stadium(match.getStadium())
                .startTime(match.getStartTime())
                .homeScore(match.getHomeScore())
                .awayScore(match.getAwayScore())
                .winner(resolveWinner(match.getHomeScore(), match.getAwayScore()))
                .gameStatus(effectiveGameStatus)
                .isDummy(match.getIsDummy())
                .homePitcher(MatchDto.pitcherOf(match.getHomePitcher()))
                .awayPitcher(MatchDto.pitcherOf(match.getAwayPitcher()))
                .aiSummary(null)
                .winProbability(deriveScheduledWinProbability(match, effectiveGameStatus, leagueTypeCode))
                .seasonId(match.getSeasonId())
                .leagueType(mapLeagueType(leagueTypeCode))
                .postSeasonSeries(mapPostSeasonSeries(leagueTypeCode))
                .seriesGameNo(seriesGameNo)
                .build();
    }

    MatchDto.WinProbabilityDto deriveScheduledWinProbability(
            MatchRangeProjection match,
            String effectiveGameStatus,
            Integer leagueTypeCode) {
        if (!"SCHEDULED".equals(effectiveGameStatus)) {
            return null;
        }

        double homeProbability = 50.0
                + HOME_FIELD_WIN_PROBABILITY_EDGE
                + resolveStartingPitcherEdge(match.getHomePitcher(), match.getAwayPitcher())
                + resolveStableScheduleEdge(match);
        if (isPostSeasonLeagueType(leagueTypeCode)) {
            homeProbability = 50.0 + ((homeProbability - 50.0) * 0.75);
        }

        long homeTenths = Math.round(clamp(
                homeProbability,
                SCHEDULED_WIN_PROBABILITY_MIN,
                SCHEDULED_WIN_PROBABILITY_MAX) * 10.0);
        double home = homeTenths / 10.0;
        double away = (1000L - homeTenths) / 10.0;
        return MatchDto.WinProbabilityDto.builder()
                .home(home)
                .away(away)
                .build();
    }

    private double resolveStartingPitcherEdge(String homePitcher, String awayPitcher) {
        boolean hasHomePitcher = homePitcher != null && !homePitcher.isBlank();
        boolean hasAwayPitcher = awayPitcher != null && !awayPitcher.isBlank();
        if (hasHomePitcher == hasAwayPitcher) {
            return 0.0;
        }
        return hasHomePitcher ? KNOWN_STARTER_WIN_PROBABILITY_EDGE : -KNOWN_STARTER_WIN_PROBABILITY_EDGE;
    }

    private double resolveStableScheduleEdge(MatchRangeProjection match) {
        int bucket = Math.floorMod(Objects.hash(
                match.getGameId(),
                match.getGameDate(),
                com.example.kbo.util.TeamCodeNormalizer.normalize(match.getHomeTeam()),
                com.example.kbo.util.TeamCodeNormalizer.normalize(match.getAwayTeam())),
                25);
        return (bucket - 12) * 0.5;
    }

    private boolean isPostSeasonLeagueType(Integer leagueTypeCode) {
        return leagueTypeCode != null && leagueTypeCode >= 2 && leagueTypeCode <= 5;
    }

    private double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 포스트시즌 경기(rawLeagueTypeCode 2~5)의 seriesGameNo를 Java에서 계산합니다.
     * DB 상관 서브쿼리를 제거한 대신 쿼리 결과 목록(game_date ASC, game_id ASC 정렬)을
     * 순회하며 같은 시즌/팀 조합 내 누적 경기 번호를 계산합니다.
     * 정규 시즌 경기(code 0,1)는 null을 반환합니다.
     */
    public Map<String, Integer> computeSeriesGameNos(List<MatchRangeProjection> matches) {
        return computeSeriesGameNos(matches, false);
    }

    public Map<String, Integer> computeSeriesGameNosForDate(List<MatchRangeProjection> matches, LocalDate gameDate) {
        Map<String, Integer> projectedSeriesGameNos = computeSeriesGameNos(matches, true);
        if (matches == null || matches.isEmpty() || gameDate == null) {
            return projectedSeriesGameNos;
        }

        List<Integer> postseasonSeasonIds = matches.stream()
                .filter(match -> match.getSeriesGameNo() == null)
                .filter(this::isPostseasonMatch)
                .map(MatchRangeProjection::getSeasonId)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (postseasonSeasonIds.isEmpty()) {
            return projectedSeriesGameNos;
        }

        List<MatchRangeProjection> history = gameRepository.findCanonicalPostseasonSeriesHistoryThroughGameDate(
                gameDate,
                postseasonSeasonIds,
                QUERYABLE_TEAM_CODES);
        Map<String, Integer> historySeriesGameNos = computeSeriesGameNos(history, false);
        if (historySeriesGameNos.isEmpty()) {
            return projectedSeriesGameNos;
        }

        Map<String, Integer> merged = new HashMap<>(projectedSeriesGameNos);
        for (MatchRangeProjection match : matches) {
            String gameId = match.getGameId();
            if (gameId != null && historySeriesGameNos.containsKey(gameId)) {
                merged.put(gameId, historySeriesGameNos.get(gameId));
            }
        }
        return merged;
    }

    Map<String, Integer> computeSeriesGameNos(List<MatchRangeProjection> matches, boolean useProjectedSeriesGameNo) {
        if (matches == null || matches.isEmpty()) {
            return Collections.emptyMap();
        }
        // key: "seasonId:teamA:teamB" (팀 코드 정렬), value: 누적 게임 수
        Map<String, Integer> seriesCounter = new HashMap<>();
        Map<String, Integer> result = new HashMap<>();
        for (MatchRangeProjection m : matches) {
            Integer code = resolveEffectiveLeagueTypeCode(m);
            if (code == null || code < 2 || code > 5) {
                continue; // 포스트시즌 외에는 계산 불필요
            }
            String gameId = m.getGameId();
            if (gameId == null) continue;
            Integer projectedSeriesGameNo = useProjectedSeriesGameNo ? m.getSeriesGameNo() : null;
            if (projectedSeriesGameNo != null) {
                result.put(gameId, projectedSeriesGameNo);
                continue;
            }
            Integer seasonId = m.getSeasonId();
            String homeTeam = m.getHomeTeam();
            String awayTeam = m.getAwayTeam();
            if (seasonId == null || homeTeam == null || awayTeam == null) {
                continue;
            }
            // 옛 팀 코드(HT/OB/SK/WO 등)와 canonical 코드가 섞여 있어도 같은 시리즈로 묶이도록 정규화한다.
            String teamA = normalizeSeriesTeamCode(homeTeam);
            String teamB = normalizeSeriesTeamCode(awayTeam);
            // 정렬하여 팀 순서에 무관한 키 생성
            String seriesKey = seasonId + ":" + (teamA.compareTo(teamB) <= 0
                    ? teamA + ":" + teamB
                    : teamB + ":" + teamA);
            int gameNo = seriesCounter.merge(seriesKey, 1, Integer::sum);
            result.put(gameId, gameNo);
        }
        return result;
    }

    private String normalizeSeriesTeamCode(String teamCode) {
        String trimmed = teamCode.trim().toUpperCase(Locale.ROOT);
        String normalized = com.example.kbo.util.TeamCodeNormalizer.normalize(trimmed);
        return normalized == null || normalized.isBlank() ? trimmed : normalized.toUpperCase(Locale.ROOT);
    }

    private boolean isPostseasonMatch(MatchRangeProjection match) {
        Integer code = resolveEffectiveLeagueTypeCode(match);
        return code != null && code >= 2 && code <= 5;
    }

    private Integer resolveEffectiveLeagueTypeCode(MatchRangeProjection match) {
        if (match == null) {
            return null;
        }
        return leagueStageResolver.resolveEffectiveLeagueTypeCode(
                match.getRawLeagueTypeCode(),
                match.getGameDate(),
                match.getSeasonId(),
                match.getGameId());
    }

    String mapLeagueType(Integer leagueTypeCode) {
        if (leagueTypeCode == null) {
            return null;
        }
        return switch (leagueTypeCode) {
            case 0 -> "REGULAR";
            case 1 -> "PRE";
            case 2, 3, 4, 5 -> "POST";
            default -> null;
        };
    }

    String mapPostSeasonSeries(Integer leagueTypeCode) {
        if (leagueTypeCode == null) {
            return null;
        }
        return switch (leagueTypeCode) {
            case 2 -> "WC";
            case 3 -> "SEMI_PO";
            case 4 -> "PO";
            case 5 -> "KS";
            default -> null;
        };
    }

    String resolveWinner(Integer homeScore, Integer awayScore) {
        if (homeScore == null || awayScore == null) {
            return null;
        }
        if (homeScore.equals(awayScore)) {
            return "draw";
        }
        return homeScore > awayScore ? "home" : "away";
    }
}
