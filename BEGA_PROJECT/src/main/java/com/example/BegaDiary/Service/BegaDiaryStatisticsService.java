package com.example.BegaDiary.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.springframework.util.StringUtils;

import com.example.BegaDiary.Entity.BegaDiary.DiaryEmoji;
import com.example.BegaDiary.Entity.BegaDiary.DiaryType;
import com.example.BegaDiary.Entity.BegaDiary.DiaryWinning;
import com.example.BegaDiary.Entity.DiaryStatisticsDto;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.BegaDiary.Repository.DiaryStatisticsRow;
import com.example.BegaDiary.Utils.BaseballConstants;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.mate.repository.PartyApplicationRepository;

import lombok.RequiredArgsConstructor;

/** 다이어리 통계 집계를 담당한다. 트랜잭션과 캐시 경계는 {@link BegaDiaryService}가 가진다. */
@RequiredArgsConstructor
class BegaDiaryStatisticsService {

    private final BegaDiaryRepository diaryRepository;
    private final CheerPostRepo cheerPostRepository;
    private final PartyApplicationRepository partyApplicationRepository;

    DiaryStatisticsDto getStatistics(Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException("User ID cannot be null");
        }
        List<DiaryStatisticsRow> diaries = diaryRepository.findStatisticsRowsByUserIdOrderByDiaryDateDesc(userId);
        return buildStatistics(userId, diaries, LocalDate.now());
    }

    /** 해당 연도의 일기만으로 통계를 집계한다. 누적 항목도 그 연도 기준이 된다. */
    DiaryStatisticsDto getSeasonStatistics(Long userId, int seasonYear) {
        if (userId == null) {
            throw new IllegalArgumentException("User ID cannot be null");
        }
        List<DiaryStatisticsRow> diaries = diaryRepository.findStatisticsRowsByUserIdOrderByDiaryDateDesc(userId)
                .stream()
                .filter(diary -> diary.getDiaryDate() != null && diary.getDiaryDate().getYear() == seasonYear)
                .toList();
        return buildStatistics(userId, diaries, LocalDate.of(seasonYear, LocalDate.now().getMonth(), 1));
    }

    private DiaryStatisticsDto buildStatistics(Long userId, List<DiaryStatisticsRow> diaries, LocalDate today) {
        List<DiaryStatisticsRow> attendedDiaries = diaries.stream()
                .filter(diary -> diary.getType() == DiaryType.ATTENDED)
                .toList();
        int currentYear = today.getYear();
        int currentMonth = today.getMonthValue();
        List<DiaryStatisticsRow> currentYearAttendedDiaries = attendedDiaries.stream()
                .filter(diary -> diary.getDiaryDate() != null)
                .filter(diary -> diary.getDiaryDate().getYear() == currentYear)
                .toList();
        int scheduledCount = (int) diaries.stream()
                .filter(diary -> diary.getType() == DiaryType.SCHEDULED)
                .filter(diary -> diary.getDiaryDate() != null)
                .filter(diary -> diary.getDiaryDate().getYear() == currentYear)
                .count();

        int totalCount = attendedDiaries.size();
        int totalWins = (int) attendedDiaries.stream()
                .filter(diary -> diary.getWinning() == DiaryWinning.WIN)
                .count();
        int totalLosses = (int) attendedDiaries.stream()
                .filter(diary -> diary.getWinning() == DiaryWinning.LOSE)
                .count();
        int totalDraws = (int) attendedDiaries.stream()
                .filter(diary -> diary.getWinning() == DiaryWinning.DRAW)
                .count();

        int monthlyCount = (int) attendedDiaries.stream()
                .filter(diary -> diary.getDiaryDate() != null)
                .filter(diary -> diary.getDiaryDate().getYear() == currentYear)
                .filter(diary -> diary.getDiaryDate().getMonthValue() == currentMonth)
                .count();
        int yearlyCount = (int) attendedDiaries.stream()
                .filter(diary -> diary.getDiaryDate() != null)
                .filter(diary -> diary.getDiaryDate().getYear() == currentYear)
                .count();
        int yearlyWins = (int) attendedDiaries.stream()
                .filter(diary -> diary.getDiaryDate() != null)
                .filter(diary -> diary.getDiaryDate().getYear() == currentYear)
                .filter(diary -> diary.getWinning() == DiaryWinning.WIN)
                .count();

        double winRate = totalCount > 0 ? (double) totalWins / totalCount * 100 : 0;
        double yearlyWinRate = yearlyCount > 0 ? (double) yearlyWins / yearlyCount * 100 : 0;

        Map<String, Long> stadiumCounts = attendedDiaries.stream()
                .map(DiaryStatisticsRow::getStadium)
                .filter(Objects::nonNull)
                .collect(Collectors.groupingBy(stadium -> stadium, Collectors.counting()));
        Map.Entry<String, Long> stadiumResult = stadiumCounts.entrySet().stream()
                .max((left, right) -> Long.compare(left.getValue(), right.getValue()))
                .orElse(null);
        String mostVisitedStadium = null;
        int mostVisitedCount = 0;
        if (stadiumResult != null) {
            String stadiumShortName = stadiumResult.getKey();
            mostVisitedStadium = BaseballConstants.getFullStadiumName(stadiumShortName);
            mostVisitedCount = stadiumResult.getValue().intValue();
        }
        Map<Integer, Integer> monthlyVisitCounts = currentYearAttendedDiaries.stream()
                .collect(Collectors.groupingBy(
                        diary -> diary.getDiaryDate().getMonthValue(),
                        Collectors.counting()))
                .entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        entry -> entry.getValue().intValue(),
                        (left, right) -> left,
                        LinkedHashMap::new));
        Map<String, Integer> stadiumVisitCounts = stadiumCounts.entrySet().stream()
                .sorted((left, right) -> {
                    int countComparison = Long.compare(right.getValue(), left.getValue());
                    if (countComparison != 0) {
                        return countComparison;
                    }
                    return BaseballConstants.getFullStadiumName(left.getKey())
                            .compareTo(BaseballConstants.getFullStadiumName(right.getKey()));
                })
                .collect(Collectors.toMap(
                        entry -> BaseballConstants.getFullStadiumName(entry.getKey()),
                        entry -> entry.getValue().intValue(),
                        (left, right) -> left,
                        LinkedHashMap::new));

        Map<Integer, Long> monthCounts = attendedDiaries.stream()
                .filter(diary -> diary.getDiaryDate() != null)
                .filter(diary -> diary.getMood() == DiaryEmoji.BEST)
                .collect(Collectors.groupingBy(
                        diary -> diary.getDiaryDate().getMonthValue(),
                        Collectors.counting()));
        Map.Entry<Integer, Long> monthResult = monthCounts.entrySet().stream()
                .max((left, right) -> Long.compare(left.getValue(), right.getValue()))
                .orElse(null);
        String happiestMonth = null;
        int happiestCount = 0;
        if (monthResult != null) {
            happiestMonth = monthResult.getKey() + "월";
            happiestCount = monthResult.getValue().intValue();
        }

        LocalDate firstDate = attendedDiaries.stream()
                .map(DiaryStatisticsRow::getDiaryDate)
                .filter(Objects::nonNull)
                .min(LocalDate::compareTo)
                .orElse(null);
        String firstDiaryDate = firstDate != null ? firstDate.toString() : null;

        int cheerPostCount = cheerPostRepository.countByUserId(userId);
        int mateParticipationCount = partyApplicationRepository.countCheckedInPartiesByUserId(userId);

        // --- New Logic Start ---

        // 1. Sort diaries by date for streak analysis (null-safe)
        List<DiaryStatisticsRow> sortedDiaries = new ArrayList<>(attendedDiaries);
        sortedDiaries.sort(Comparator.comparing(
                DiaryStatisticsRow::getDiaryDate,
                Comparator.nullsLast(Comparator.naturalOrder())));

        // 2. Streak Analysis
        int currentWinStreak = 0;
        int currentLossStreak = 0;
        int longestWinStreak = 0;

        int tempWinStreak = 0;

        for (DiaryStatisticsRow diary : sortedDiaries) {
            if (diary.getWinning() == DiaryWinning.WIN) {
                tempWinStreak++;
                longestWinStreak = Math.max(longestWinStreak, tempWinStreak);
            } else {
                tempWinStreak = 0;
            }
        }

        // Calculate current streaks (counting backwards from most recent)
        for (int i = sortedDiaries.size() - 1; i >= 0; i--) {
            DiaryStatisticsRow diary = sortedDiaries.get(i);
            if (diary.getWinning() == DiaryWinning.WIN) {
                if (currentLossStreak == 0)
                    currentWinStreak++;
                else
                    break;
            } else if (diary.getWinning() == DiaryWinning.LOSE) {
                if (currentWinStreak == 0)
                    currentLossStreak++;
                else
                    break;
            } else {
                break; // Draw breaks current streak count for simplicity
            }
        }

        // 3. Opponent & Day Analysis
        Map<String, DiaryStatisticsDto.OpponentStats> opponentStatsMap = new java.util.HashMap<>();
        Map<String, DiaryStatisticsDto.DayStats> dayStatsMap = new java.util.HashMap<>();

        String myTeamCode = diaries.stream()
                .map(DiaryStatisticsRow::getFavoriteTeamId)
                .filter(StringUtils::hasText)
                .findFirst()
                .orElse("");
        final String favoriteTeamCode = myTeamCode;
        int homeVisitCount = favoriteTeamCode.isEmpty() ? 0 : (int) currentYearAttendedDiaries.stream()
                .filter(diary -> favoriteTeamCode.equals(diary.getHomeTeam()))
                .count();
        int awayVisitCount = favoriteTeamCode.isEmpty() ? 0 : (int) currentYearAttendedDiaries.stream()
                .filter(diary -> favoriteTeamCode.equals(diary.getAwayTeam()))
                .count();

        for (DiaryStatisticsRow diary : attendedDiaries) {
            // Opponent Analysis
            if (!myTeamCode.isEmpty() && (diary.getHomeTeam() != null || diary.getAwayTeam() != null)) {
                String home = diary.getHomeTeam();
                String away = diary.getAwayTeam();
                String opponent;

                // Simple check: if home is my team, away is opponent, etc.
                // Note: Team codes in DB might differ (e.g., 'Doosan' vs 'OB'), assuming
                // standard codes
                if (myTeamCode.equals(home))
                    opponent = BaseballConstants.getTeamKoreanName(away);
                else if (myTeamCode.equals(away))
                    opponent = BaseballConstants.getTeamKoreanName(home);
                else {
                    // If my team isn't playing, maybe just record the one I didn't pick?
                    // Or skip. For now, we skip neutral games for opponent stats
                    opponent = null;
                }

                if (opponent != null) {
                    DiaryStatisticsDto.OpponentStats stats = opponentStatsMap.getOrDefault(opponent,
                            DiaryStatisticsDto.OpponentStats.builder().wins(0).losses(0).draws(0).build());
                    if (diary.getWinning() == DiaryWinning.WIN)
                        stats.setWins(stats.getWins() + 1);
                    else if (diary.getWinning() == DiaryWinning.LOSE)
                        stats.setLosses(stats.getLosses() + 1);
                    else
                        stats.setDraws(stats.getDraws() + 1);
                    opponentStatsMap.put(opponent, stats);
                }
            }

            // Day Analysis
            String dayOfWeek = getDayOfWeekKorean(diary.getDiaryDate().getDayOfWeek());
            DiaryStatisticsDto.DayStats dStats = dayStatsMap.getOrDefault(dayOfWeek,
                    DiaryStatisticsDto.DayStats.builder().count(0).wins(0).build());
            dStats.setCount(dStats.getCount() + 1);
            if (diary.getWinning() == DiaryWinning.WIN)
                dStats.setWins(dStats.getWins() + 1);
            dayStatsMap.put(dayOfWeek, dStats);
        }

        // Calculate rates
        opponentStatsMap.values().forEach(s -> {
            int total = s.getWins() + s.getLosses() + s.getDraws();
            s.setWinRate(total > 0 ? (double) s.getWins() / total * 100 : 0);
        });

        dayStatsMap.values().forEach(s -> {
            s.setWinRate(s.getCount() > 0 ? (double) s.getWins() / s.getCount() * 100 : 0);
        });

        // Find Best/Worst/Lucky
        String bestOpponent = opponentStatsMap.entrySet().stream()
                .filter(e -> (e.getValue().getWins() + e.getValue().getLosses() + e.getValue().getDraws()) >= 2) // Min
                                                                                                                 // 2
                                                                                                                 // games
                .max((e1, e2) -> Double.compare(e1.getValue().getWinRate(), e2.getValue().getWinRate()))
                .map(Map.Entry::getKey).orElse("-");

        String worstOpponent = opponentStatsMap.entrySet().stream()
                .filter(e -> (e.getValue().getWins() + e.getValue().getLosses() + e.getValue().getDraws()) >= 2)
                .min((e1, e2) -> Double.compare(e1.getValue().getWinRate(), e2.getValue().getWinRate()))
                .map(Map.Entry::getKey).orElse("-");

        String luckyDay = dayStatsMap.entrySet().stream()
                .max((e1, e2) -> Double.compare(e1.getValue().getWinRate(), e2.getValue().getWinRate()))
                .map(Map.Entry::getKey).orElse("-");

        // 4. Badges
        List<String> earnedBadges = new ArrayList<>();
        if (totalCount >= 1)
            earnedBadges.add("ticket"); // 첫 직관
        if (totalCount >= 10)
            earnedBadges.add("flame"); // 불꽃 응원단

        // Count unique stadiums
        long uniqueStadiums = attendedDiaries.stream().map(DiaryStatisticsRow::getStadium).distinct().count();
        if (uniqueStadiums >= 3)
            earnedBadges.add("map-pin"); // 구장 마스터

        if (totalCount >= 10 && winRate >= 60.0)
            earnedBadges.add("sparkles"); // 승리요정
        if (totalCount >= 50)
            earnedBadges.add("crown"); // 레전드

        // --- New Logic End ---

        Map<String, Long> emojiCounts = attendedDiaries.stream()
                .collect(Collectors.groupingBy(
                        diary -> diary.getMood().getKoreanName(),
                        Collectors.counting()));

        return Objects.requireNonNull(DiaryStatisticsDto.builder()
                .totalCount(totalCount)
                .totalWins(totalWins)
                .totalLosses(totalLosses)
                .totalDraws(totalDraws)
                .winRate(Math.round(winRate * 10) / 10.0)
                .monthlyCount(monthlyCount)
                .yearlyCount(yearlyCount)
                .yearlyWins(yearlyWins)
                .yearlyWinRate(Math.round(yearlyWinRate * 10) / 10.0)
                .mostVisitedStadium(mostVisitedStadium)
                .mostVisitedCount(mostVisitedCount)
                .monthlyVisitCounts(monthlyVisitCounts)
                .stadiumVisitCounts(stadiumVisitCounts)
                .homeVisitCount(homeVisitCount)
                .awayVisitCount(awayVisitCount)
                .scheduledCount(scheduledCount)
                .happiestMonth(happiestMonth)
                .happiestCount(happiestCount)
                .firstDiaryDate(firstDiaryDate)
                .cheerPostCount(cheerPostCount)
                .mateParticipationCount(mateParticipationCount)
                .emojiCounts(emojiCounts)
                .currentWinStreak(currentWinStreak)
                .longestWinStreak(longestWinStreak)
                .currentLossStreak(currentLossStreak)
                .opponentWinRates(opponentStatsMap)
                .bestOpponent(bestOpponent)
                .worstOpponent(worstOpponent)
                .dayOfWeekStats(dayStatsMap)
                .luckyDay(luckyDay)
                .earnedBadges(earnedBadges)
                .build());
    }

    private String getDayOfWeekKorean(java.time.DayOfWeek dayOfWeek) {
        switch (dayOfWeek) {
            case MONDAY:
                return "월";
            case TUESDAY:
                return "화";
            case WEDNESDAY:
                return "수";
            case THURSDAY:
                return "목";
            case FRIDAY:
                return "금";
            case SATURDAY:
                return "토";
            case SUNDAY:
                return "일";
            default:
                return "";
        }
    }
}
