package com.example.cheerboard.service;

import com.example.cheerboard.dto.CheerBattleRecapDto;
import com.example.cheerboard.dto.CheerBattleRecapDto.GameBattleRecap;
import com.example.kbo.entity.GameEntity;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.util.TeamCodeNormalizer;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CheerBattleRecapService {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final GameRepository gameRepository;
    private final CheerBattleService cheerBattleService;

    public CheerBattleRecapDto getRecap(LocalDate requestedDate) {
        LocalDate targetDate = requestedDate != null ? requestedDate : LocalDate.now(KST);
        List<GameEntity> games = gameRepository.findByGameDate(targetDate);
        if (games == null || games.isEmpty()) {
            return new CheerBattleRecapDto(targetDate, 0, List.of());
        }

        List<GameBattleRecap> recaps = games.stream()
                .filter(game -> !Boolean.TRUE.equals(game.getIsDummy()))
                .map(this::toGameRecap)
                .sorted(Comparator
                        .comparingInt(GameBattleRecap::totalVotes).reversed()
                        .thenComparing(GameBattleRecap::gameId, Comparator.nullsLast(String::compareTo)))
                .toList();

        int totalVotesAcrossGames = recaps.stream()
                .mapToInt(GameBattleRecap::totalVotes)
                .sum();

        return new CheerBattleRecapDto(targetDate, totalVotesAcrossGames, recaps);
    }

    private GameBattleRecap toGameRecap(GameEntity game) {
        String homeTeam = normalizeTeam(game.getHomeTeam());
        String awayTeam = normalizeTeam(game.getAwayTeam());
        Map<String, Integer> stats = cheerBattleService.getGameStats(game.getGameId());

        int homeVotes = extractVotes(stats, homeTeam, game.getHomeTeam());
        int awayVotes = extractVotes(stats, awayTeam, game.getAwayTeam());
        int totalVotes = homeVotes + awayVotes;

        double homeRate = totalVotes > 0 ? roundOneDecimal((homeVotes * 100.0) / totalVotes) : 50.0;
        double awayRate = totalVotes > 0 ? roundOneDecimal(100.0 - homeRate) : 50.0;

        String winnerTeam = resolveBattleWinner(homeTeam, awayTeam, homeVotes, awayVotes);
        String shareText = buildShareText(awayTeam, homeTeam, winnerTeam, homeRate, awayRate, totalVotes);

        return new GameBattleRecap(
                game.getGameId(),
                game.getStadium(),
                homeTeam,
                awayTeam,
                game.getHomeScore(),
                game.getAwayScore(),
                game.getGameStatus(),
                homeVotes,
                awayVotes,
                totalVotes,
                homeRate,
                awayRate,
                winnerTeam,
                shareText);
    }

    private String normalizeTeam(String teamCode) {
        if (teamCode == null || teamCode.isBlank()) {
            return "";
        }
        return TeamCodeNormalizer.normalize(teamCode);
    }

    private int extractVotes(Map<String, Integer> stats, String normalizedCode, String rawCode) {
        if (stats == null || stats.isEmpty()) {
            return 0;
        }
        if (stats.containsKey(normalizedCode)) {
            return Math.max(0, stats.getOrDefault(normalizedCode, 0));
        }
        if (rawCode != null && stats.containsKey(rawCode)) {
            return Math.max(0, stats.getOrDefault(rawCode, 0));
        }
        return 0;
    }

    private String resolveBattleWinner(String homeTeam, String awayTeam, int homeVotes, int awayVotes) {
        if (homeVotes == awayVotes) {
            return "DRAW";
        }
        return homeVotes > awayVotes ? homeTeam : awayTeam;
    }

    private double roundOneDecimal(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private String buildShareText(
            String awayTeam,
            String homeTeam,
            String winnerTeam,
            double homeRate,
            double awayRate,
            int totalVotes) {
        if (totalVotes == 0) {
            return "[응원 배틀] " + awayTeam + " vs " + homeTeam + " 응원 화력 대결 참여해 보세요! #BEGA #응원배틀";
        }
        if ("DRAW".equals(winnerTeam)) {
            return "[응원 배틀 리캡] " + awayTeam + " vs " + homeTeam
                    + " 팽팽한 50:50 접전! (총 " + totalVotes + "표) #BEGA #응원배틀";
        }
        double winnerRate = winnerTeam.equals(homeTeam) ? homeRate : awayRate;
        return "[응원 배틀 리캡] " + awayTeam + " vs " + homeTeam + " — "
                + winnerTeam + " 팬 화력 우세! (" + winnerRate + "% · 총 " + totalVotes + "표) #BEGA #응원배틀";
    }
}
