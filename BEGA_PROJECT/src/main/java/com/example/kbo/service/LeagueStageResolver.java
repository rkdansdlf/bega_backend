package com.example.kbo.service;

import com.example.kbo.entity.GameEntity;
import com.example.kbo.repository.GameRepository;
import com.example.kbo.util.KstDates;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class LeagueStageResolver {

    /** 현재/미래 시즌에서 아직 시작일이 없는 단계의 빈 결과를 재사용하는 시간. */
    static final Duration EMPTY_STAGE_START_DATE_TTL = Duration.ofMinutes(2);

    private final GameRepository gameRepository;
    private final Clock clock;

    private final Map<Integer, CachedRawLeagueType> rawLeagueTypeCache = new ConcurrentHashMap<>();
    /**
     * (시즌 연도, 단계) 별 시작일 캐시.
     * <ul>
     *   <li>확인된 시작일: 명시적 무효화({@link #clearCache()} / {@link #evictSeason(int)}) 전까지 캐시</li>
     *   <li>지난 시즌의 빈 결과: 더 이상 바뀌지 않으므로 명시적 무효화 전까지 캐시</li>
     *   <li>현재/미래 시즌의 빈 결과: 첫 경기가 진행되면 바로 반영되도록 짧은 TTL 동안만 캐시</li>
     * </ul>
     */
    private final Map<Long, CachedStageStartDate> postseasonStartDateCache = new ConcurrentHashMap<>();

    @Autowired
    public LeagueStageResolver(GameRepository gameRepository) {
        this(gameRepository, Clock.systemDefaultZone());
    }

    LeagueStageResolver(GameRepository gameRepository, Clock clock) {
        this.gameRepository = gameRepository;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    public Integer resolveEffectiveLeagueTypeCode(GameEntity game) {
        if (game == null) {
            return null;
        }

        return resolveEffectiveLeagueTypeCode(
                null,
                game.getGameDate(),
                game.getSeasonId(),
                game.getGameId());
    }

    public Integer resolveEffectiveLeagueTypeCode(
            Integer rawLeagueTypeCode,
            LocalDate gameDate,
            Integer seasonId,
            String gameId) {
        Integer resolvedRawLeagueTypeCode = rawLeagueTypeCode != null
                ? rawLeagueTypeCode
                : resolveRawLeagueTypeCode(seasonId);
        if (resolvedRawLeagueTypeCode == null) {
            resolvedRawLeagueTypeCode = inferRegularSeasonLeagueTypeCode(gameDate, seasonId);
        }
        if (!isPostseasonCode(resolvedRawLeagueTypeCode)) {
            return resolvedRawLeagueTypeCode;
        }

        Integer inferredLeagueTypeCode = inferPostseasonLeagueTypeCode(gameDate, resolvedRawLeagueTypeCode);
        if (!isPostseasonCode(inferredLeagueTypeCode)) {
            return resolvedRawLeagueTypeCode;
        }
        if (resolvedRawLeagueTypeCode.equals(inferredLeagueTypeCode)) {
            return resolvedRawLeagueTypeCode;
        }

        log.warn(
                "[LeagueStageResolver] Overriding postseason stage gameId={} seasonId={} raw={} inferred={} gameDate={}",
                gameId,
                seasonId,
                resolvedRawLeagueTypeCode,
                inferredLeagueTypeCode,
                gameDate);
        return inferredLeagueTypeCode;
    }

    public Integer resolveRawLeagueTypeCode(Integer seasonId) {
        if (seasonId == null) {
            return null;
        }
        Instant now = clock.instant();
        CachedRawLeagueType cached = rawLeagueTypeCache.get(seasonId);
        if (cached != null && cached.isValidAt(now)) {
            return cached.leagueTypeCode().orElse(null);
        }

        Optional<Integer> fetched = Optional.empty();
        Optional<Integer> repositoryValue = gameRepository.findLeagueTypeCodeBySeasonId(seasonId);
        if (repositoryValue != null) {
            fetched = repositoryValue;
        }
        Instant expiresAt = fetched.isPresent() ? null : now.plus(EMPTY_STAGE_START_DATE_TTL);
        rawLeagueTypeCache.put(seasonId, new CachedRawLeagueType(fetched, expiresAt));
        return fetched.orElse(null);
    }

    /**
     * repair_season_classification 등 외부 시즌 보정 작업 후 캐시된 시즌/단계 매핑을 즉시 비운다.
     */
    public void clearCache() {
        int rawEntries = rawLeagueTypeCache.size();
        int stageEntries = postseasonStartDateCache.size();
        rawLeagueTypeCache.clear();
        postseasonStartDateCache.clear();
        log.info(
                "[LeagueStageResolver] Cleared stage caches rawLeagueTypeEntries={} postseasonStartDateEntries={}",
                rawEntries,
                stageEntries);
    }

    /**
     * 해당 시즌 연도의 캐시만 무효화한다. 다른 시즌의 캐시는 그대로 유지한다.
     *
     * <p>postseasonStartDateCache 는 (연도 * 10 + 단계) 키라 직접 제거할 수 있다. 반면 rawLeagueTypeCache 는
     * season_id 키이고 season_id 는 연도에서 계산할 수 없다(정규시즌은 2026, 포스트시즌 행은 2604 / 20264 처럼
     * 단계별로 값이 다르다). 캐시 값에 연도를 같이 저장하려면 채울 때마다 연도 조회(추가 쿼리)가 필요해
     * 기존 호출 패턴이 바뀌므로, 무효화 시점에만 kbo_seasons 에서 해당 연도의 season_id 목록을 조회해
     * 그 키만 제거한다. 캐시에 있으나 kbo_seasons 에 아직 없는 "빈 결과" 중 정규시즌 관례(season_id == 연도)
     * 키는 함께 제거하고, 나머지 빈 결과는 TTL 로 곧 만료된다. 조회가 실패하면 stale 값을 남기지 않도록
     * 전체를 비우는 쪽(clearCache 와 같은 동작)으로 안전하게 폴백한다.
     * 보정 작업이 season_year 자체를 바꿨다면 이전 연도와 새 연도 모두에 대해 호출해야 한다.
     */
    public void evictSeason(int seasonYear) {
        for (int code = 2; code <= 5; code++) {
            postseasonStartDateCache.remove(seasonYear * 10L + code);
        }

        Set<Integer> seasonIds = new HashSet<>();
        seasonIds.add(seasonYear);
        try {
            List<Integer> found = gameRepository.findSeasonIdsBySeasonYear(seasonYear);
            if (found != null) {
                seasonIds.addAll(found);
            }
        } catch (RuntimeException e) {
            log.warn(
                    "[LeagueStageResolver] Failed to look up season ids for seasonYear={}, clearing all raw league types",
                    seasonYear,
                    e);
            rawLeagueTypeCache.clear();
            return;
        }
        seasonIds.stream().filter(Objects::nonNull).forEach(rawLeagueTypeCache::remove);
    }

    private Integer inferRegularSeasonLeagueTypeCode(LocalDate gameDate, Integer seasonId) {
        if (gameDate == null || seasonId == null) {
            return null;
        }
        return seasonId.equals(gameDate.getYear()) ? 0 : null;
    }

    private Integer inferPostseasonLeagueTypeCode(LocalDate gameDate, Integer rawLeagueTypeCode) {
        if (gameDate == null) {
            return null;
        }
        PostseasonStartDates startDates = loadPostseasonStartDates(gameDate.getYear());
        return startDates.resolveLeagueTypeCode(gameDate, rawLeagueTypeCode);
    }

    private PostseasonStartDates loadPostseasonStartDates(int seasonYear) {
        return new PostseasonStartDates(
                loadPostseasonStartDate(2, seasonYear),
                loadPostseasonStartDate(3, seasonYear),
                loadPostseasonStartDate(4, seasonYear),
                loadPostseasonStartDate(5, seasonYear));
    }

    private LocalDate loadPostseasonStartDate(int leagueTypeCode, int seasonYear) {
        long cacheKey = seasonYear * 10L + leagueTypeCode;
        Instant now = clock.instant();
        CachedStageStartDate cached = postseasonStartDateCache.get(cacheKey);
        if (cached != null && cached.isValidAt(now)) {
            return cached.startDate();
        }
        LocalDate todayKst = KstDates.today(clock);
        LocalDate fetched = gameRepository.findConfiguredStartDateByTypeFromSeasonYear(leagueTypeCode, seasonYear)
                .or(() -> gameRepository.findFirstStartDateByTypeFromSeasonYear(
                        leagueTypeCode, seasonYear, todayKst))
                .orElse(null);
        boolean permanent = fetched != null || seasonYear < todayKst.getYear();
        postseasonStartDateCache.put(
                cacheKey,
                new CachedStageStartDate(fetched, permanent ? null : now.plus(EMPTY_STAGE_START_DATE_TTL)));
        return fetched;
    }

    /** expiresAt이 null이면 명시적 무효화 전까지 만료되지 않는다. */
    private record CachedRawLeagueType(Optional<Integer> leagueTypeCode, Instant expiresAt) {
        private boolean isValidAt(Instant now) {
            return expiresAt == null || now.isBefore(expiresAt);
        }
    }

    /** expiresAt이 null이면 명시적 무효화 전까지 만료되지 않는다. */
    private record CachedStageStartDate(LocalDate startDate, Instant expiresAt) {
        private boolean isValidAt(Instant now) {
            return expiresAt == null || now.isBefore(expiresAt);
        }
    }

    private boolean isPostseasonCode(Integer leagueTypeCode) {
        return leagueTypeCode != null && leagueTypeCode >= 2 && leagueTypeCode <= 5;
    }

    private record PostseasonStartDates(
            LocalDate wildCardStart,
            LocalDate semiPlayoffStart,
            LocalDate playoffStart,
            LocalDate koreanSeriesStart) {

        private Integer resolveLeagueTypeCode(LocalDate gameDate, Integer rawLeagueTypeCode) {
            if (gameDate == null) {
                return null;
            }
            if (rawLeagueTypeCode == null) {
                return inferHighestKnownStartedStage(gameDate);
            }

            Integer highestKnownStartedStage = inferHighestKnownStartedStage(gameDate);
            if (highestKnownStartedStage != null && highestKnownStartedStage > rawLeagueTypeCode) {
                return highestKnownStartedStage;
            }
            if (highestKnownStartedStage == null || highestKnownStartedStage.equals(rawLeagueTypeCode)) {
                return rawLeagueTypeCode;
            }
            if (canSafelyDowngrade(rawLeagueTypeCode, highestKnownStartedStage, gameDate)) {
                return highestKnownStartedStage;
            }
            return rawLeagueTypeCode;
        }

        private Integer inferHighestKnownStartedStage(LocalDate gameDate) {
            if (koreanSeriesStart != null && !gameDate.isBefore(koreanSeriesStart)) {
                return 5;
            }
            if (playoffStart != null && !gameDate.isBefore(playoffStart)) {
                return 4;
            }
            if (semiPlayoffStart != null && !gameDate.isBefore(semiPlayoffStart)) {
                return 3;
            }
            if (wildCardStart != null && !gameDate.isBefore(wildCardStart)) {
                return 2;
            }
            return null;
        }

        private boolean canSafelyDowngrade(int rawLeagueTypeCode, int targetLeagueTypeCode, LocalDate gameDate) {
            for (int stage = rawLeagueTypeCode; stage > targetLeagueTypeCode; stage--) {
                LocalDate stageStart = stageStart(stage);
                if (stageStart == null || !gameDate.isBefore(stageStart)) {
                    return false;
                }
            }
            return true;
        }

        private LocalDate stageStart(int leagueTypeCode) {
            return switch (leagueTypeCode) {
                case 2 -> wildCardStart;
                case 3 -> semiPlayoffStart;
                case 4 -> playoffStart;
                case 5 -> koreanSeriesStart;
                default -> null;
            };
        }
    }
}
