package com.example.BegaDiary.Service;

import com.example.BegaDiary.Entity.DiarySeasonReportDto;
import com.example.BegaDiary.Entity.DiaryStatisticsDto;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 사용자의 직관 일기 통계를 바탕으로 시즌 직관 승률 리포트와 공유 카드 문구를 생성한다.
 */
@Service
@RequiredArgsConstructor
public class DiarySeasonReportService {

    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    private final BegaDiaryService diaryService;

    @Transactional(readOnly = true)
    public DiarySeasonReportDto buildSeasonReport(Long userId) {
        int seasonYear = LocalDate.now(SEOUL_ZONE).getYear();
        DiaryStatisticsDto season = diaryService.getSeasonStatistics(userId, seasonYear);
        DiaryStatisticsDto lifetime = diaryService.getStatistics(userId);
        // 배지는 한 번 얻으면 유지되므로 누적 통계를 따른다.
        season.setEarnedBadges(lifetime.getEarnedBadges());
        return buildSeasonReport(season, seasonYear, safeInt(lifetime.getTotalCount()) > 0);
    }

    DiarySeasonReportDto buildSeasonReport(DiaryStatisticsDto stats, int seasonYear, boolean hasPastRecords) {
        int totalCount = safeInt(stats != null ? stats.getTotalCount() : null);
        int totalWins = safeInt(stats != null ? stats.getTotalWins() : null);
        int totalLosses = safeInt(stats != null ? stats.getTotalLosses() : null);
        int totalDraws = safeInt(stats != null ? stats.getTotalDraws() : null);
        double winRate = roundOneDecimal(safeDouble(stats != null ? stats.getWinRate() : null));
        int yearlyCount = safeInt(stats != null ? stats.getYearlyCount() : null);
        int yearlyWins = safeInt(stats != null ? stats.getYearlyWins() : null);
        double yearlyWinRate = roundOneDecimal(safeDouble(stats != null ? stats.getYearlyWinRate() : null));
        int longestWinStreak = safeInt(stats != null ? stats.getLongestWinStreak() : null);
        int currentWinStreak = safeInt(stats != null ? stats.getCurrentWinStreak() : null);
        int homeVisits = safeInt(stats != null ? stats.getHomeVisitCount() : null);
        int awayVisits = safeInt(stats != null ? stats.getAwayVisitCount() : null);
        String mostVisitedStadium = stats != null ? stats.getMostVisitedStadium() : null;
        int mostVisitedCount = safeInt(stats != null ? stats.getMostVisitedCount() : null);
        String bestOpponent = winningOpponent(stats);
        String luckyDay = winningDay(stats);
        String happiestMonth = stats != null ? stats.getHappiestMonth() : null;
        List<String> earnedBadges = stats != null && stats.getEarnedBadges() != null
                ? List.copyOf(stats.getEarnedBadges())
                : List.of();

        boolean awaitingSeason = totalCount == 0 && hasPastRecords;
        Persona persona = awaitingSeason
                ? new Persona("시즌 첫 직관 대기 중", "올해 첫 직관 일기를 남기면 시즌 리포트가 채워집니다.")
                : classifyPersona(totalCount, winRate, longestWinStreak, homeVisits, awayVisits);
        List<String> highlights = buildHighlights(
                totalCount,
                winRate,
                longestWinStreak,
                mostVisitedStadium,
                mostVisitedCount,
                bestOpponent,
                luckyDay,
                happiestMonth);
        String shareSummaryText = awaitingSeason
                ? String.format("[BEGA %d 직관 리포트] 올해 첫 직관을 기다리는 중!", seasonYear)
                : buildShareSummaryText(
                seasonYear,
                persona.title(),
                totalCount,
                totalWins,
                totalDraws,
                totalLosses,
                winRate,
                longestWinStreak,
                mostVisitedStadium);

        return new DiarySeasonReportDto(
                seasonYear,
                persona.title(),
                persona.tagline(),
                totalCount,
                totalWins,
                totalLosses,
                totalDraws,
                winRate,
                yearlyCount,
                yearlyWins,
                yearlyWinRate,
                longestWinStreak,
                currentWinStreak,
                mostVisitedStadium,
                mostVisitedCount,
                bestOpponent,
                luckyDay,
                happiestMonth,
                highlights,
                earnedBadges,
                shareSummaryText);
    }

    private Persona classifyPersona(
            int totalCount,
            double winRate,
            int longestWinStreak,
            int homeVisits,
            int awayVisits) {
        if (totalCount == 0) {
            return new Persona(
                    "첫 직관 루키",
                    "첫 직관 일기를 남기면 나만의 승률 리포트와 배지가 채워집니다.");
        }
        if (totalCount >= 5 && winRate >= 70.0) {
            return new Persona(
                    "직관 불패 승리 요정",
                    String.format("직관 승률 %.1f%%로 경기장에 갈 때마다 팀에 승리를 부르는 핵심 요정입니다.", winRate));
        }
        if (totalCount >= 3 && winRate >= 60.0) {
            return new Persona(
                    "승리 요정",
                    String.format("승률 %.1f%%의 탄탄한 직관 기운을 유지하고 있습니다.", winRate));
        }
        if (totalCount >= 3 && awayVisits > homeVisits) {
            return new Persona(
                    "전국 원정대",
                    String.format("원정 직관 %d경기로 홈보다 원정 구장을 더 누비는 열정 팬입니다.", awayVisits));
        }
        if (longestWinStreak >= 3) {
            return new Persona(
                    "연승 메이커",
                    String.format("최장 %d연승 직관 기록을 보유한 흐름의 주인공입니다.", longestWinStreak));
        }
        if (totalCount >= 10) {
            return new Persona(
                    "열정 직관 단골",
                    String.format("누적 %d경기 직관으로 시즌을 함께 채워가고 있습니다.", totalCount));
        }
        return new Persona(
                "야구장 직관러",
                String.format("총 %d경기 직관 기록이 쌓였습니다. 다음 경기에서 승률을 끌어올려보세요.", totalCount));
    }

    private List<String> buildHighlights(
            int totalCount,
            double winRate,
            int longestWinStreak,
            String mostVisitedStadium,
            int mostVisitedCount,
            String bestOpponent,
            String luckyDay,
            String happiestMonth) {
        List<String> items = new ArrayList<>();
        if (totalCount == 0) {
            items.add("첫 직관 일기를 작성하면 구장·상대팀·요일별 승률 분석이 시작됩니다.");
            return List.copyOf(items);
        }
        if (StringUtils.hasText(mostVisitedStadium) && mostVisitedCount > 0) {
            items.add(String.format("최애 구장: %s (%d회 방문)", mostVisitedStadium, mostVisitedCount));
        }
        if (longestWinStreak >= 2) {
            items.add(String.format("최장 직관 %d연승 달성", longestWinStreak));
        }
        if (StringUtils.hasText(bestOpponent)) {
            items.add(String.format("가장 강했던 상대: %s", bestOpponent));
        }
        if (StringUtils.hasText(luckyDay)) {
            items.add(String.format("승률이 가장 높은 요일: %s요일", luckyDay));
        }
        if (items.size() < 3 && StringUtils.hasText(happiestMonth)) {
            items.add(String.format("가장 즐거웠던 달: %s", happiestMonth));
        }
        if (items.isEmpty()) {
            items.add(String.format("누적 %d경기 직관 · 승률 %.1f%%", totalCount, winRate));
        }
        return List.copyOf(items);
    }

    private String buildShareSummaryText(
            int seasonYear,
            String personaTitle,
            int totalCount,
            int totalWins,
            int totalDraws,
            int totalLosses,
            double winRate,
            int longestWinStreak,
            String mostVisitedStadium) {
        if (totalCount == 0) {
            return String.format("[BEGA %d 직관 리포트] 아직 첫 직관 전! 올해 첫 직관 기록을 시작합니다.", seasonYear);
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("[BEGA %d 직관 리포트] %s", seasonYear, personaTitle));
        sb.append(String.format(" | %d경기 %d승 %d무 %d패 (승률 %.1f%%)",
                totalCount, totalWins, totalDraws, totalLosses, winRate));
        if (longestWinStreak >= 2) {
            sb.append(String.format(" | 최장 %d연승", longestWinStreak));
        }
        if (StringUtils.hasText(mostVisitedStadium)) {
            sb.append(String.format(" | 최애 구장 %s", mostVisitedStadium));
        }
        return sb.toString();
    }

    /** 값이 없음을 뜻하는 "-"와, 한 번도 이기지 못한 상대는 제외한다. */
    private String winningOpponent(DiaryStatisticsDto stats) {
        String name = stats != null ? stats.getBestOpponent() : null;
        if (name == null || "-".equals(name)) {
            return null;
        }
        var record = stats.getOpponentWinRates() != null ? stats.getOpponentWinRates().get(name) : null;
        return record != null && record.getWins() == 0 ? null : name;
    }

    private String winningDay(DiaryStatisticsDto stats) {
        String day = stats != null ? stats.getLuckyDay() : null;
        if (day == null || "-".equals(day)) {
            return null;
        }
        var record = stats.getDayOfWeekStats() != null ? stats.getDayOfWeekStats().get(day) : null;
        return record != null && record.getWins() == 0 ? null : day;
    }

    private int safeInt(Integer value) {
        return value != null ? value : 0;
    }

    private double safeDouble(Double value) {
        return value != null && Double.isFinite(value) ? value : 0.0;
    }

    private double roundOneDecimal(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private record Persona(String title, String tagline) {
    }
}
