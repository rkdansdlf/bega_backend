package com.example.homepage;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.common.exception.UserNotFoundException;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.kbo.util.TeamCodeResolver;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class HomeFavoriteTeamFocusService {

    private static final int UPCOMING_LOOKAHEAD_DAYS = 7;
    private static final Set<String> INACTIVE_SCHEDULE_STATUSES = Set.of("CANCELLED", "CANCEL", "POSTPONED");

    private final UserRepository userRepository;
    private final TeamRepository teamRepository;
    private final HomePageGameService homePageGameService;

    public HomeFavoriteTeamFocusDto getFavoriteTeamFocus(Long userId, LocalDate baseDate) {
        UserEntity user = userRepository.findByIdWithFavoriteTeam(userId)
                .orElseThrow(() -> new UserNotFoundException(userId));

        String rawFavoriteTeamId = user.getFavoriteTeamId();
        if (rawFavoriteTeamId == null || rawFavoriteTeamId.isBlank() || "없음".equals(rawFavoriteTeamId.trim())) {
            return HomeFavoriteTeamFocusDto.builder()
                    .hasGameToday(false)
                    .focusType("NO_FAVORITE_TEAM")
                    .headline("응원팀을 설정하면 오늘 경기와 다음 일정을 바로 확인할 수 있습니다.")
                    .build();
        }

        String teamId = TeamCodeNormalizer.normalize(rawFavoriteTeamId);
        Optional<TeamEntity> teamOpt = teamRepository.findByTeamId(teamId);
        TeamEntity fallbackTeam = resolveMatchingFavoriteTeam(user.getFavoriteTeam(), teamId);
        String teamName = teamOpt.map(TeamEntity::getTeamName)
                .or(() -> Optional.ofNullable(fallbackTeam).map(TeamEntity::getTeamName))
                .filter(name -> !name.isBlank())
                .orElseGet(() -> nonBlank(TeamCodeResolver.getDisplayName(teamId), teamId));
        String teamColor = teamOpt.map(TeamEntity::getColor)
                .or(() -> Optional.ofNullable(fallbackTeam).map(TeamEntity::getColor))
                .orElse(null);

        List<HomePageGameDto> todayGames = homePageGameService.getGamesByDate(baseDate);
        Optional<HomePageGameDto> todayMatch = findTeamGame(todayGames, teamId);
        if (todayMatch.isPresent()) {
            return buildMatchedFocus(
                    teamId,
                    teamName,
                    teamColor,
                    true,
                    "TODAY_GAME",
                    baseDate.toString(),
                    todayMatch.get());
        }

        List<HomePageScheduledGameDto> upcomingWindow = homePageGameService.getScheduledGamesWindow(
                baseDate.plusDays(1),
                baseDate.plusDays(UPCOMING_LOOKAHEAD_DAYS));
        Optional<HomePageScheduledGameDto> nextMatch = findNextScheduledGame(upcomingWindow, teamId);
        if (nextMatch.isPresent()) {
            HomePageScheduledGameDto scheduled = nextMatch.get();
            HomePageGameDto converted = toHomePageGameDto(scheduled);
            String focusDate = scheduled.getSourceDate() != null ? scheduled.getSourceDate() : baseDate.plusDays(1).toString();
            return buildMatchedFocus(
                    teamId,
                    teamName,
                    teamColor,
                    false,
                    "NEXT_SCHEDULED_GAME",
                    focusDate,
                    converted);
        }

        return HomeFavoriteTeamFocusDto.builder()
                .teamId(teamId)
                .teamName(teamName)
                .teamColor(teamColor)
                .hasGameToday(false)
                .focusType("NO_UPCOMING_GAME")
                .focusDate(baseDate.toString())
                .headline(teamName + "의 향후 " + UPCOMING_LOOKAHEAD_DAYS + "일 내 예정된 경기가 없습니다.")
                .build();
    }

    private TeamEntity resolveMatchingFavoriteTeam(TeamEntity favoriteTeam, String normalizedTeamId) {
        if (favoriteTeam == null || favoriteTeam.getTeamId() == null) {
            return null;
        }
        return matchesTeam(favoriteTeam.getTeamId(), normalizedTeamId) ? favoriteTeam : null;
    }

    private Optional<HomePageGameDto> findTeamGame(List<HomePageGameDto> games, String normalizedTeamId) {
        if (games == null || games.isEmpty()) {
            return Optional.empty();
        }
        return games.stream()
                .filter(game -> matchesTeam(game.getHomeTeam(), normalizedTeamId)
                        || matchesTeam(game.getAwayTeam(), normalizedTeamId))
                .min(Comparator
                        .comparingInt((HomePageGameDto game) -> isInactiveStatus(game.getGameStatus()) ? 1 : 0)
                        .thenComparing(game -> sortableTime(game.getTime())));
    }

    private Optional<HomePageScheduledGameDto> findNextScheduledGame(
            List<HomePageScheduledGameDto> games,
            String normalizedTeamId) {
        if (games == null || games.isEmpty()) {
            return Optional.empty();
        }
        return games.stream()
                .filter(game -> !isInactiveStatus(game.getGameStatus()))
                .filter(game -> matchesTeam(game.getHomeTeam(), normalizedTeamId)
                        || matchesTeam(game.getAwayTeam(), normalizedTeamId))
                .min(Comparator
                        .comparing((HomePageScheduledGameDto game) ->
                                game.getSourceDate() != null ? game.getSourceDate() : "9999-99-99")
                        .thenComparing(game -> sortableTime(game.getTime())));
    }

    private boolean isInactiveStatus(String status) {
        if (status == null || status.isBlank()) {
            return false;
        }
        return INACTIVE_SCHEDULE_STATUSES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    private String sortableTime(String time) {
        return (time != null && !time.isBlank()) ? time.trim() : "99:99";
    }

    private boolean matchesTeam(String candidate, String normalizedTeamId) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        return normalizedTeamId.equalsIgnoreCase(TeamCodeNormalizer.normalize(candidate));
    }

    private HomeFavoriteTeamFocusDto buildMatchedFocus(
            String teamId,
            String teamName,
            String teamColor,
            boolean hasGameToday,
            String focusType,
            String focusDate,
            HomePageGameDto game) {
        boolean isHomeGame = matchesTeam(game.getHomeTeam(), teamId);
        String opponentTeamId = isHomeGame
                ? TeamCodeNormalizer.normalize(game.getAwayTeam())
                : TeamCodeNormalizer.normalize(game.getHomeTeam());
        String opponentTeamName = isHomeGame
                ? nonBlank(game.getAwayTeamFull(), opponentTeamId)
                : nonBlank(game.getHomeTeamFull(), opponentTeamId);
        String locationLabel = isHomeGame ? "홈경기" : "원정경기";
        String timeLabel = game.getTime() != null && !game.getTime().isBlank() ? game.getTime() : "";

        String headline = hasGameToday
                ? String.format("%s 오늘 %s vs %s %s", teamName, locationLabel, opponentTeamName, timeLabel).trim()
                : String.format("오늘은 %s 휴식일 · 다음 경기 %s vs %s", teamName, focusDate, opponentTeamName);

        return HomeFavoriteTeamFocusDto.builder()
                .teamId(teamId)
                .teamName(teamName)
                .teamColor(teamColor)
                .hasGameToday(hasGameToday)
                .focusType(focusType)
                .focusDate(focusDate)
                .homeGame(isHomeGame)
                .opponentTeamId(opponentTeamId)
                .opponentTeamName(opponentTeamName)
                .game(game)
                .headline(headline)
                .build();
    }

    private HomePageGameDto toHomePageGameDto(HomePageScheduledGameDto scheduled) {
        return HomePageGameDto.builder()
                .gameId(scheduled.getGameId())
                .gameDate(scheduled.getSourceDate())
                .sourceDate(scheduled.getSourceDate())
                .time(scheduled.getTime())
                .stadium(scheduled.getStadium())
                .gameStatus(scheduled.getGameStatus())
                .gameStatusKr(scheduled.getGameStatusKr())
                .gameInfo(scheduled.getGameInfo())
                .leagueType(scheduled.getLeagueType())
                .homeTeam(scheduled.getHomeTeam())
                .homeTeamFull(scheduled.getHomeTeamFull())
                .awayTeam(scheduled.getAwayTeam())
                .awayTeamFull(scheduled.getAwayTeamFull())
                .homeScore(scheduled.getHomeScore())
                .awayScore(scheduled.getAwayScore())
                .build();
    }

    private String nonBlank(String primary, String fallback) {
        return (primary != null && !primary.isBlank()) ? primary : fallback;
    }
}
