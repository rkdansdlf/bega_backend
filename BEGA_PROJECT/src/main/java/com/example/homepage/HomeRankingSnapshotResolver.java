package com.example.homepage;

import com.example.kbo.validation.ManualBaseballDataRequiredException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.time.LocalDate;
import java.time.Year;
import java.util.List;

@Component
@Slf4j
public class HomeRankingSnapshotResolver {

    private static final String RANKING_FALLBACK_SOURCE_MESSAGE = "순위 데이터를 불러오지 못했습니다.";

    private final HomePageGameService homePageGameService;

    public HomeRankingSnapshotResolver(HomePageGameService homePageGameService) {
        this.homePageGameService = homePageGameService;
    }

    public HomeRankingSnapshotDto loadUncached(LocalDate date, Integer seasonYear) {
        try {
            LeagueStartDatesDto startDates = seasonYear == null ? homePageGameService.getLeagueStartDates() : null;
            return seasonYear == null
                    ? safeResolveRankingSnapshot(date, startDates)
                    : safeResolveExactSeasonRankingSnapshot(seasonYear);
        } catch (Exception e) {
            rethrowRequiredDataOrDatabaseFailure(e);
            log.warn("Failed to load ranking snapshot for date={}, seasonYear={}: {}", date, seasonYear, e.getMessage());
            return seasonYear == null
                    ? buildFallbackRankingSnapshot(date, homePageGameService.getLeagueStartDates())
                    : buildExplicitSeasonFallbackRankingSnapshot(seasonYear);
        }
    }

    public HomeRankingSnapshotDto buildFallbackRankingSnapshot(LocalDate date, LeagueStartDatesDto startDates) {
        boolean offSeason = isOffSeason(date, startDates);
        int rankingSeasonYear = offSeason ? date.getYear() - 1 : date.getYear();
        return HomeRankingSnapshotDto.builder()
                .rankingSeasonYear(rankingSeasonYear)
                .rankingSourceMessage("순위 데이터를 불러오지 못했습니다.")
                .isOffSeason(offSeason)
                .rankings(List.of())
                .build();
    }

    public HomeRankingSnapshotDto buildExplicitSeasonFallbackRankingSnapshot(int seasonYear) {
        return HomeRankingSnapshotDto.builder()
                .rankingSeasonYear(seasonYear)
                .rankingSourceMessage("순위 데이터를 불러오지 못했습니다.")
                .isOffSeason(false)
                .rankings(List.of())
                .build();
    }

    public boolean isFallbackRankingSnapshot(HomeRankingSnapshotDto rankingSnapshot) {
        return rankingSnapshot == null
                || RANKING_FALLBACK_SOURCE_MESSAGE.equals(rankingSnapshot.getRankingSourceMessage());
    }

    public HomeRankingSnapshotDto buildFastFallbackRankingSnapshot(LocalDate date, Integer seasonYear) {
        return seasonYear == null
                ? buildFallbackRankingSnapshot(date, (LeagueStartDatesDto) null)
                : buildExplicitSeasonFallbackRankingSnapshot(seasonYear);
    }

    public HomeRankingSnapshotDto buildFallbackRankingSnapshot(LocalDate date, Integer seasonYear) {
        return seasonYear == null
                ? buildFallbackRankingSnapshot(date, homePageGameService.getLeagueStartDates())
                : buildExplicitSeasonFallbackRankingSnapshot(seasonYear);
    }

    public HomeRankingSnapshotDto safeResolveRankingSnapshot(LocalDate date, LeagueStartDatesDto startDates) {
        try {
            return resolveRankingSnapshot(date, startDates);
        } catch (Exception e) {
            rethrowRequiredDataOrDatabaseFailure(e);
            log.warn("Failed to resolve ranking snapshot for date={}: {}", date, e.getMessage());
            return buildFallbackRankingSnapshot(date, startDates);
        }
    }

    public HomeRankingSnapshotDto safeResolveExactSeasonRankingSnapshot(int seasonYear) {
        try {
            return resolveExactSeasonRankingSnapshot(seasonYear);
        } catch (Exception e) {
            rethrowRequiredDataOrDatabaseFailure(e);
            log.warn("Failed to resolve exact season ranking snapshot for seasonYear={}: {}", seasonYear, e.getMessage());
            return buildExplicitSeasonFallbackRankingSnapshot(seasonYear);
        }
    }

    public HomeRankingSnapshotDto resolveRankingSnapshot(LocalDate selectedDate, LeagueStartDatesDto startDates) {
        boolean isOffSeason = isOffSeason(selectedDate, startDates);
        int baseSeasonYear = isOffSeason ? selectedDate.getYear() - 1 : selectedDate.getYear();

        List<HomePageTeamRankingDto> baseRankings = homePageGameService.getTeamRankings(baseSeasonYear);
        if (!baseRankings.isEmpty()) {
            return HomeRankingSnapshotDto.builder()
                    .rankingSeasonYear(baseSeasonYear)
                    .rankingSourceMessage(baseSeasonYear + " 시즌 순위 데이터")
                    .isOffSeason(isOffSeason)
                    .rankings(baseRankings)
                    .build();
        }

        if (!isOffSeason) {
            return HomeRankingSnapshotDto.builder()
                    .rankingSeasonYear(baseSeasonYear)
                    .rankingSourceMessage(baseSeasonYear + " 시즌 데이터가 아직 집계되지 않았습니다.")
                    .isOffSeason(false)
                    .rankings(List.of())
                    .build();
        }

        int fallbackSeasonYear = baseSeasonYear - 1;
        List<HomePageTeamRankingDto> fallbackRankings = homePageGameService.getTeamRankings(fallbackSeasonYear);
        if (!fallbackRankings.isEmpty()) {
            return HomeRankingSnapshotDto.builder()
                    .rankingSeasonYear(fallbackSeasonYear)
                    .rankingSourceMessage(fallbackSeasonYear + " 시즌 순위 데이터")
                    .isOffSeason(true)
                    .rankings(fallbackRankings)
                    .build();
        }

        return HomeRankingSnapshotDto.builder()
                .rankingSeasonYear(baseSeasonYear)
                .rankingSourceMessage("현재 시즌과 전시즌(전년도) 데이터가 없습니다.")
                .isOffSeason(true)
                .rankings(List.of())
                .build();
    }

    public HomeRankingSnapshotDto resolveExactSeasonRankingSnapshot(int seasonYear) {
        List<HomePageTeamRankingDto> rankings = homePageGameService.getTeamRankings(seasonYear);
        if (!rankings.isEmpty()) {
            return HomeRankingSnapshotDto.builder()
                    .rankingSeasonYear(seasonYear)
                    .rankingSourceMessage(seasonYear + " 시즌 순위 데이터")
                    .isOffSeason(false)
                    .rankings(rankings)
                    .build();
        }

        return HomeRankingSnapshotDto.builder()
                .rankingSeasonYear(seasonYear)
                .rankingSourceMessage(seasonYear + " 시즌 데이터가 아직 집계되지 않았습니다.")
                .isOffSeason(false)
                .rankings(List.of())
                .build();
    }

    public boolean isOffSeason(LocalDate targetDate, LeagueStartDatesDto startDates) {
        if (targetDate == null) {
            return false;
        }

        LocalDate normalizedStartDate = parseRegularSeasonStart(targetDate, startDates);
        if (normalizedStartDate == null) {
            int month = targetDate.getMonthValue();
            int day = targetDate.getDayOfMonth();
            return month >= 11 || month <= 2 || (month == 3 && day < 22);
        }

        int month = targetDate.getMonthValue();
        return month >= 11 || month <= 2 || targetDate.isBefore(normalizedStartDate);
    }

    LocalDate parseRegularSeasonStart(LocalDate targetDate, LeagueStartDatesDto startDates) {
        if (targetDate == null || startDates == null || startDates.getRegularSeasonStart() == null) {
            return null;
        }

        try {
            LocalDate parsed = LocalDate.parse(startDates.getRegularSeasonStart());
            int targetYear = targetDate.getYear();
            int month = parsed.getMonthValue();
            int day = Math.min(parsed.getDayOfMonth(), parsed.getMonth().length(Year.isLeap(targetYear)));
            return LocalDate.of(targetYear, month, day);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void rethrowRequiredDataOrDatabaseFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ManualBaseballDataRequiredException manualDataRequired) {
                throw manualDataRequired;
            }
            if (cause instanceof DataAccessException dataAccessException) {
                throw dataAccessException;
            }
            if (cause instanceof CannotCreateTransactionException transactionException) {
                throw transactionException;
            }
            if (cause instanceof SQLTransientException || cause instanceof SQLRecoverableException) {
                throw new TransientDataAccessResourceException("Home database read temporarily unavailable", cause);
            }
            if (cause instanceof SQLException) {
                throw new IllegalStateException("Home database read failed", cause);
            }
        }
    }
}
