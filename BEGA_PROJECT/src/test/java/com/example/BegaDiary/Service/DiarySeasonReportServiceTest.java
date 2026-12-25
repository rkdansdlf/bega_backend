package com.example.BegaDiary.Service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.BegaDiary.Entity.DiarySeasonReportDto;
import com.example.BegaDiary.Entity.DiaryStatisticsDto;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DiarySeasonReportServiceTest {

    private final BegaDiaryService diaryService = mock(BegaDiaryService.class);
    private final DiarySeasonReportService reportService = new DiarySeasonReportService(diaryService);

    @Test
    void classifiesHighWinRateFanAsUndefeatedVictoryFairy() {
        DiaryStatisticsDto stats = DiaryStatisticsDto.builder()
                .totalCount(10)
                .totalWins(8)
                .totalLosses(2)
                .totalDraws(0)
                .winRate(80.0)
                .yearlyCount(10)
                .yearlyWins(8)
                .yearlyWinRate(80.0)
                .longestWinStreak(4)
                .currentWinStreak(2)
                .homeVisitCount(7)
                .awayVisitCount(3)
                .mostVisitedStadium("잠실야구장")
                .mostVisitedCount(6)
                .bestOpponent("두산")
                .luckyDay("토")
                .earnedBadges(List.of("승리 요정"))
                .build();

        DiarySeasonReportDto report = reportService.buildSeasonReport(stats, 2026, true);

        assertThat(report.personaTitle()).isEqualTo("직관 불패 승리 요정");
        assertThat(report.winRate()).isEqualTo(80.0);
        assertThat(report.highlights()).anyMatch(item -> item.contains("잠실야구장"));
        assertThat(report.highlights()).anyMatch(item -> item.contains("4연승"));
        assertThat(report.highlights()).contains("승률이 가장 높은 요일: 토요일");
        assertThat(report.shareSummaryText()).contains("[BEGA 2026 직관 리포트]");
        assertThat(report.shareSummaryText()).contains("8승 0무 2패");
    }

    @Test
    void classifiesAwayHeavyFanAsRoadWarrior() {
        DiaryStatisticsDto stats = DiaryStatisticsDto.builder()
                .totalCount(6)
                .totalWins(3)
                .totalLosses(3)
                .totalDraws(0)
                .winRate(50.0)
                .homeVisitCount(1)
                .awayVisitCount(5)
                .longestWinStreak(1)
                .build();

        DiarySeasonReportDto report = reportService.buildSeasonReport(stats, 2026, true);

        assertThat(report.personaTitle()).isEqualTo("전국 원정대");
        assertThat(report.personaTagline()).contains("원정 직관 5경기");
    }

    @Test
    void handlesEmptyDiaryGracefully() {
        when(diaryService.getSeasonStatistics(eq(42L), anyInt())).thenReturn(DiaryStatisticsDto.builder().build());
        when(diaryService.getStatistics(42L)).thenReturn(DiaryStatisticsDto.builder().build());

        DiarySeasonReportDto report = reportService.buildSeasonReport(42L);

        assertThat(report.personaTitle()).isEqualTo("첫 직관 루키");
        assertThat(report.totalCount()).isZero();
        assertThat(report.highlights()).isNotEmpty();
        assertThat(report.shareSummaryText()).contains("첫 직관");
    }

    @Test
    void classifiesStreakMakerWhenWinStreakReachesThree() {
        DiaryStatisticsDto stats = DiaryStatisticsDto.builder()
                .totalCount(6)
                .totalWins(3)
                .totalLosses(3)
                .totalDraws(0)
                .winRate(50.0)
                .homeVisitCount(4)
                .awayVisitCount(2)
                .longestWinStreak(3)
                .build();

        DiarySeasonReportDto report = reportService.buildSeasonReport(stats, 2026, true);

        assertThat(report.personaTitle()).isEqualTo("연승 메이커");
        assertThat(report.highlights()).anyMatch(item -> item.contains("3연승"));
    }

    @Test
    void omitsOpponentAndDayHighlightsWhenStatisticsHaveNoValue() {
        DiaryStatisticsDto stats = DiaryStatisticsDto.builder()
                .totalCount(1)
                .bestOpponent("-")
                .luckyDay("-")
                .build();

        DiarySeasonReportDto report = reportService.buildSeasonReport(stats, 2026, true);

        assertThat(report.highlights()).noneMatch(item -> item.contains("상대") || item.contains("요일"));
    }

    @Test
    void omitsOpponentAndDayWithoutAnyWin() {
        DiaryStatisticsDto stats = DiaryStatisticsDto.builder()
                .totalCount(2)
                .totalLosses(2)
                .bestOpponent("두산")
                .opponentWinRates(Map.of("두산", DiaryStatisticsDto.OpponentStats.builder().losses(2).build()))
                .luckyDay("토")
                .dayOfWeekStats(Map.of("토", DiaryStatisticsDto.DayStats.builder().count(2).build()))
                .build();

        DiarySeasonReportDto report = reportService.buildSeasonReport(stats, 2026, true);

        assertThat(report.bestOpponent()).isNull();
        assertThat(report.luckyDay()).isNull();
        assertThat(report.highlights()).noneMatch(item -> item.contains("상대") || item.contains("요일"));
    }

    @Test
    void waitsForFirstGameWhenOnlyPastSeasonsHaveRecords() {
        when(diaryService.getSeasonStatistics(eq(7L), anyInt()))
                .thenReturn(DiaryStatisticsDto.builder().totalCount(0).build());
        when(diaryService.getStatistics(7L))
                .thenReturn(DiaryStatisticsDto.builder().totalCount(12).earnedBadges(List.of("flame")).build());

        DiarySeasonReportDto report = reportService.buildSeasonReport(7L);

        assertThat(report.personaTitle()).isEqualTo("시즌 첫 직관 대기 중");
        assertThat(report.totalCount()).isZero();
        assertThat(report.earnedBadges()).containsExactly("flame");
    }
}
