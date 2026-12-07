package com.example.kbo.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.kbo.repository.GameRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class LeagueStageResolverTest {

    private static final int PLAYOFF = 4;
    private static final int KOREAN_SERIES = 5;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Mock
    private GameRepository gameRepository;

    @Test
    @DisplayName("현재 시즌의 빈 단계 시작일은 짧은 TTL 동안만 캐시되고, 만료 후 새 시작일을 반영한 뒤 영구 캐시한다")
    void currentSeasonEmptyStageStartDateIsCachedOnlyForShortTtl() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-27T03:00:00Z"), SEOUL);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);
        LocalDate gameDate = LocalDate.of(2026, 10, 27);
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(anyInt(), eq(2026)))
                .thenReturn(Optional.empty());
        when(gameRepository.findFirstStartDateByTypeFromSeasonYear(anyInt(), eq(2026), any(LocalDate.class)))
                .thenReturn(Optional.empty());

        assertThat(resolve(resolver, gameDate)).isEqualTo(PLAYOFF);

        when(gameRepository.findFirstStartDateByTypeFromSeasonYear(eq(KOREAN_SERIES), eq(2026), any(LocalDate.class)))
                .thenReturn(Optional.of(LocalDate.of(2026, 10, 26)));

        clock.advance(Duration.ofSeconds(60));
        assertThat(resolve(resolver, gameDate)).isEqualTo(PLAYOFF);
        verify(gameRepository, times(1)).findFirstStartDateByTypeFromSeasonYear(eq(KOREAN_SERIES), eq(2026), any(LocalDate.class));

        clock.advance(LeagueStageResolver.EMPTY_STAGE_START_DATE_TTL);
        assertThat(resolve(resolver, gameDate)).isEqualTo(KOREAN_SERIES);
        verify(gameRepository, times(2)).findFirstStartDateByTypeFromSeasonYear(eq(KOREAN_SERIES), eq(2026), any(LocalDate.class));

        clock.advance(Duration.ofDays(1));
        assertThat(resolve(resolver, gameDate)).isEqualTo(KOREAN_SERIES);
        verify(gameRepository, times(2)).findFirstStartDateByTypeFromSeasonYear(eq(KOREAN_SERIES), eq(2026), any(LocalDate.class));
        verify(gameRepository, times(3)).findFirstStartDateByTypeFromSeasonYear(eq(PLAYOFF), eq(2026), any(LocalDate.class));
    }

    @Test
    @DisplayName("지난 시즌의 빈 단계 시작일은 영구 캐시되어 TTL이 지나도 다시 조회하지 않는다")
    void pastSeasonEmptyStageStartDateIsCachedPermanently() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-27T03:00:00Z"), SEOUL);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);
        LocalDate gameDate = LocalDate.of(2025, 10, 27);
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(anyInt(), eq(2025)))
                .thenReturn(Optional.empty());
        when(gameRepository.findFirstStartDateByTypeFromSeasonYear(anyInt(), eq(2025), any(LocalDate.class)))
                .thenReturn(Optional.empty());

        assertThat(resolver.resolveEffectiveLeagueTypeCode(PLAYOFF, gameDate, 20254, "20251027LGHH0"))
                .isEqualTo(PLAYOFF);
        clock.advance(Duration.ofHours(6));
        assertThat(resolver.resolveEffectiveLeagueTypeCode(PLAYOFF, gameDate, 20254, "20251027LGHH0"))
                .isEqualTo(PLAYOFF);

        verify(gameRepository, times(1)).findFirstStartDateByTypeFromSeasonYear(eq(KOREAN_SERIES), eq(2025), any(LocalDate.class));
        verify(gameRepository, times(1)).findConfiguredStartDateByTypeFromSeasonYear(KOREAN_SERIES, 2025);
    }

    @Test
    @DisplayName("빈 season_id 조회 결과는 짧은 TTL 후 만료되어 신규 kbo_seasons 보정을 반영한다")
    void emptyRawLeagueTypeExpiresAfterShortTtl() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-10T03:00:00Z"), SEOUL);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);
        when(gameRepository.findLeagueTypeCodeBySeasonId(9901)).thenReturn(Optional.empty());

        assertThat(resolver.resolveRawLeagueTypeCode(9901)).isNull();

        when(gameRepository.findLeagueTypeCodeBySeasonId(9901)).thenReturn(Optional.of(5));
        clock.advance(Duration.ofSeconds(30));
        assertThat(resolver.resolveRawLeagueTypeCode(9901)).isNull();

        clock.advance(LeagueStageResolver.EMPTY_STAGE_START_DATE_TTL);
        assertThat(resolver.resolveRawLeagueTypeCode(9901)).isEqualTo(5);
        verify(gameRepository, times(2)).findLeagueTypeCodeBySeasonId(9901);
    }

    @Test
    @DisplayName("clearCache 호출 시 확정된 포스트시즌 시작일과 season_id 매핑 캐시가 즉시 무효화된다")
    void clearCacheEvictsConfirmedStageStartDatesAndRawLeagueTypes() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-20T03:00:00Z"), SEOUL);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);
        LocalDate gameDate = LocalDate.of(2026, 10, 26);

        when(gameRepository.findLeagueTypeCodeBySeasonId(2604)).thenReturn(Optional.of(4));
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(anyInt(), eq(2026)))
                .thenReturn(Optional.empty());
        when(gameRepository.findFirstStartDateByTypeFromSeasonYear(anyInt(), eq(2026), any(LocalDate.class)))
                .thenReturn(Optional.empty());
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(KOREAN_SERIES, 2026))
                .thenReturn(Optional.of(LocalDate.of(2026, 10, 28)));

        assertThat(resolver.resolveEffectiveLeagueTypeCode(null, gameDate, 2604, "20261026LGHH0"))
                .isEqualTo(PLAYOFF);

        // repair_season_classification updates kbo_seasons start_date to 10-26
        when(gameRepository.findConfiguredStartDateByTypeFromSeasonYear(KOREAN_SERIES, 2026))
                .thenReturn(Optional.of(LocalDate.of(2026, 10, 26)));

        resolver.clearCache();

        assertThat(resolver.resolveEffectiveLeagueTypeCode(null, gameDate, 2604, "20261026LGHH0"))
                .isEqualTo(KOREAN_SERIES);
        verify(gameRepository, times(2)).findLeagueTypeCodeBySeasonId(2604);
        verify(gameRepository, times(2)).findConfiguredStartDateByTypeFromSeasonYear(KOREAN_SERIES, 2026);
    }

    @Test
    @DisplayName("evictSeason은 해당 시즌 연도의 season_id 캐시만 비우고 다른 시즌 캐시는 그대로 유지한다")
    void evictSeasonDropsOnlyThatSeasonsRawLeagueTypes() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-20T03:00:00Z"), SEOUL);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);
        when(gameRepository.findLeagueTypeCodeBySeasonId(2026)).thenReturn(Optional.of(0));
        when(gameRepository.findLeagueTypeCodeBySeasonId(2604)).thenReturn(Optional.of(4));
        when(gameRepository.findLeagueTypeCodeBySeasonId(2025)).thenReturn(Optional.of(0));
        when(gameRepository.findLeagueTypeCodeBySeasonId(2504)).thenReturn(Optional.of(4));
        when(gameRepository.findSeasonIdsBySeasonYear(2026)).thenReturn(List.of(2026, 2604));

        assertThat(resolver.resolveRawLeagueTypeCode(2026)).isEqualTo(0);
        assertThat(resolver.resolveRawLeagueTypeCode(2604)).isEqualTo(4);
        assertThat(resolver.resolveRawLeagueTypeCode(2025)).isEqualTo(0);
        assertThat(resolver.resolveRawLeagueTypeCode(2504)).isEqualTo(4);

        // repair 작업 후 2026 시즌의 단계 매핑이 바뀐 상황
        when(gameRepository.findLeagueTypeCodeBySeasonId(2604)).thenReturn(Optional.of(5));
        resolver.evictSeason(2026);

        assertThat(resolver.resolveRawLeagueTypeCode(2604)).isEqualTo(5);
        assertThat(resolver.resolveRawLeagueTypeCode(2026)).isEqualTo(0);
        verify(gameRepository, times(2)).findLeagueTypeCodeBySeasonId(2604);
        verify(gameRepository, times(2)).findLeagueTypeCodeBySeasonId(2026);

        // 다른 시즌(2025)은 캐시에서 계속 제공된다.
        assertThat(resolver.resolveRawLeagueTypeCode(2025)).isEqualTo(0);
        assertThat(resolver.resolveRawLeagueTypeCode(2504)).isEqualTo(4);
        verify(gameRepository, times(1)).findLeagueTypeCodeBySeasonId(2025);
        verify(gameRepository, times(1)).findLeagueTypeCodeBySeasonId(2504);
        verify(gameRepository, times(1)).findSeasonIdsBySeasonYear(2026);
    }

    @Test
    @DisplayName("evictSeason은 kbo_seasons에 아직 없는 정규시즌 관례 키(season_id == 연도)의 빈 캐시도 비운다")
    void evictSeasonAlsoDropsRegularSeasonConventionKey() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-20T03:00:00Z"), SEOUL);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);
        when(gameRepository.findLeagueTypeCodeBySeasonId(2026)).thenReturn(Optional.empty());

        assertThat(resolver.resolveRawLeagueTypeCode(2026)).isNull();

        when(gameRepository.findLeagueTypeCodeBySeasonId(2026)).thenReturn(Optional.of(0));
        resolver.evictSeason(2026);

        assertThat(resolver.resolveRawLeagueTypeCode(2026)).isEqualTo(0);
        verify(gameRepository, times(2)).findLeagueTypeCodeBySeasonId(2026);
    }

    @Test
    @DisplayName("evictSeason의 season_id 조회가 실패하면 stale 값을 남기지 않도록 raw 캐시 전체를 비운다")
    void evictSeasonFallsBackToClearingAllRawEntriesWhenLookupFails() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-20T03:00:00Z"), SEOUL);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);
        when(gameRepository.findLeagueTypeCodeBySeasonId(2504)).thenReturn(Optional.of(4));
        when(gameRepository.findSeasonIdsBySeasonYear(2026)).thenThrow(new IllegalStateException("db down"));

        assertThat(resolver.resolveRawLeagueTypeCode(2504)).isEqualTo(4);
        resolver.evictSeason(2026);
        assertThat(resolver.resolveRawLeagueTypeCode(2504)).isEqualTo(4);

        verify(gameRepository, times(2)).findLeagueTypeCodeBySeasonId(2504);
    }

    @Test
    @DisplayName("evictSeason은 해당 시즌의 포스트시즌 시작일 캐시만 비운다")
    void evictSeasonDropsOnlyThatSeasonsPostseasonStartDates() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-20T03:00:00Z"), SEOUL);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);
        LocalDate date2025 = LocalDate.of(2025, 10, 27);
        LocalDate date2026 = LocalDate.of(2026, 10, 27);

        resolver.resolveEffectiveLeagueTypeCode(PLAYOFF, date2025, 20254, "20251027LGHH0");
        resolver.resolveEffectiveLeagueTypeCode(PLAYOFF, date2026, 20264, "20261027LGHH0");
        resolver.evictSeason(2026);
        resolver.resolveEffectiveLeagueTypeCode(PLAYOFF, date2025, 20254, "20251027LGHH0");
        resolver.resolveEffectiveLeagueTypeCode(PLAYOFF, date2026, 20264, "20261027LGHH0");

        verify(gameRepository, times(1)).findConfiguredStartDateByTypeFromSeasonYear(KOREAN_SERIES, 2025);
        verify(gameRepository, times(2)).findConfiguredStartDateByTypeFromSeasonYear(KOREAN_SERIES, 2026);
    }

    @Test
    @DisplayName("단계 시작일 fallback 쿼리에는 시계 존이 UTC여도 KST 기준 오늘이 전달된다")
    void passesKstTodayToFirstStartDateQueryEvenWhenClockZoneIsUtc() {
        // 2026-05-20T00:30+09:00 == 2026-05-19T15:30Z: UTC로는 아직 전날이다.
        Clock clock = Clock.fixed(Instant.parse("2026-05-19T15:30:00Z"), ZoneOffset.UTC);
        LeagueStageResolver resolver = new LeagueStageResolver(gameRepository, clock);

        resolver.resolveEffectiveLeagueTypeCode(PLAYOFF, LocalDate.of(2026, 5, 20), 20264, "20260520LGHH0");

        verify(gameRepository).findFirstStartDateByTypeFromSeasonYear(
                KOREAN_SERIES, 2026, LocalDate.of(2026, 5, 20));
        verify(gameRepository, never()).findFirstStartDateByTypeFromSeasonYear(
                anyInt(), anyInt(), eq(LocalDate.of(2026, 5, 19)));
    }

    private Integer resolve(LeagueStageResolver resolver, LocalDate gameDate) {
        return resolver.resolveEffectiveLeagueTypeCode(PLAYOFF, gameDate, 20264, "20261027LGHH0");
    }

    private static final class MutableClock extends Clock {
        private Instant instant;
        private final ZoneId zone;

        private MutableClock(Instant instant, ZoneId zone) {
            this.instant = instant;
            this.zone = zone;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
