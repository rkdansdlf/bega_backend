package com.example.prediction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.MockedStatic;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.serializer.SerializationException;

import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserRepository;
import com.example.common.config.CacheConfig;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.ConflictBusinessException;
import com.example.common.exception.NotFoundBusinessException;
import com.example.kbo.repository.GameRepository;

@ExtendWith(MockitoExtension.class)
class RankingPredictionServiceTest {

    @Mock
    private RankingPredictionRepository rankingPredictionRepository;

    @Mock
    private GameRepository gameRepository;

    @Mock
    private com.example.homepage.HomePageTeamRepository homePageTeamRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private com.example.notification.service.NotificationService notificationService;

    private static final Clock KST_EARLY_MORNING_CLOCK =
            Clock.fixed(Instant.parse("2026-05-19T15:30:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY_KST = LocalDate.of(2026, 5, 20);

    private RankingPredictionService rankingPredictionService;

    @BeforeEach
    void setUp() {
        CacheManager cacheManager = new ConcurrentMapCacheManager(
                CacheConfig.RANKING_PREDICTION_CONTEXT,
                CacheConfig.RANKING_SHARE_IDS);
        rankingPredictionService = new RankingPredictionService(
                rankingPredictionRepository,
                gameRepository,
                homePageTeamRepository,
                userRepository,
                cacheManager,
                notificationService);
        rankingPredictionService.setClock(KST_EARLY_MORNING_CLOCK);
    }

    @Test
    void getPrediction_includesOpaqueShareId() {
        UUID uniqueId = UUID.randomUUID();
        RankingPrediction prediction = new RankingPrediction("7", 2026, List.of("LG", "SS"));
        UserEntity user = UserEntity.builder()
                .id(7L)
                .uniqueId(uniqueId)
                .handle("@tester")
                .name("tester")
                .email("tester@example.com")
                .role("ROLE_USER")
                .build();

        when(rankingPredictionRepository.findByUserIdAndSeasonYear("7", 2026))
                .thenReturn(Optional.of(prediction));
        when(userRepository.findById(7L)).thenReturn(Optional.of(user));
        when(gameRepository.findTeamRankingsBySeason(2026, TODAY_KST)).thenReturn(List.of());
        when(gameRepository.findTeamRankingsBySeason(2025, TODAY_KST)).thenReturn(List.of());
        when(homePageTeamRepository.findAllById(any())).thenReturn(List.of());

        RankingPredictionResponseDto response = rankingPredictionService.getPrediction("7", 2026);

        assertThat(response).isNotNull();
        assertThat(response.getShareId()).isEqualTo(uniqueId.toString());
        assertThat(response.getTeamIdsInOrder()).containsExactly("LG", "SS");
    }

    @Test
    void getPredictionByShareIdAndSeason_resolvesUuidToUserPrediction() {
        UUID uniqueId = UUID.randomUUID();
        RankingPrediction prediction = new RankingPrediction("7", 2026, List.of("LG"));
        UserEntity user = UserEntity.builder()
                .id(7L)
                .uniqueId(uniqueId)
                .handle("@tester")
                .name("tester")
                .email("tester@example.com")
                .role("ROLE_USER")
                .build();

        when(userRepository.findByUniqueId(uniqueId)).thenReturn(Optional.of(user));
        when(rankingPredictionRepository.findByUserIdAndSeasonYear("7", 2026))
                .thenReturn(Optional.of(prediction));
        when(gameRepository.findTeamRankingsBySeason(2026, TODAY_KST)).thenReturn(List.of());
        when(gameRepository.findTeamRankingsBySeason(2025, TODAY_KST)).thenReturn(List.of());
        when(homePageTeamRepository.findAllById(any())).thenReturn(List.of());

        RankingPredictionResponseDto response = rankingPredictionService.getPredictionByShareIdAndSeason(
                uniqueId.toString(),
                2026);

        assertThat(response).isNotNull();
        assertThat(response.getShareId()).isEqualTo(uniqueId.toString());
        assertThat(response.getTeamIdsInOrder()).containsExactly("LG");
    }

    @Test
    void getPredictionByShareIdAndSeason_rejectsNonUuidIdentifiers() {
        assertThatThrownBy(() -> rankingPredictionService.getPredictionByShareIdAndSeason("7", 2026))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("공유 식별자 형식이 올바르지 않습니다.");
    }

    @Test
    void getPrediction_reusesCachedRankingContextAndShareId() {
        UUID uniqueId = UUID.randomUUID();
        RankingPrediction prediction = new RankingPrediction("7", 2026, List.of("LG", "SS"));
        UserEntity user = UserEntity.builder()
                .id(7L)
                .uniqueId(uniqueId)
                .handle("@tester")
                .name("tester")
                .email("tester@example.com")
                .role("ROLE_USER")
                .build();

        when(rankingPredictionRepository.findByUserIdAndSeasonYear("7", 2026))
                .thenReturn(Optional.of(prediction));
        when(userRepository.findById(7L)).thenReturn(Optional.of(user));
        when(gameRepository.findTeamRankingsBySeason(2026, TODAY_KST)).thenReturn(List.<Object[]>of(new Object[] { 1, "LG" }));
        when(gameRepository.findTeamRankingsBySeason(2025, TODAY_KST)).thenReturn(List.<Object[]>of(new Object[] { 3, "LG" }));
        when(homePageTeamRepository.findAllById(any())).thenReturn(List.of());

        RankingPredictionResponseDto first = rankingPredictionService.getPrediction("7", 2026);
        RankingPredictionResponseDto second = rankingPredictionService.getPrediction("7", 2026);

        assertThat(first.getShareId()).isEqualTo(uniqueId.toString());
        assertThat(second.getShareId()).isEqualTo(uniqueId.toString());
        org.mockito.Mockito.verify(gameRepository, org.mockito.Mockito.times(1)).findTeamRankingsBySeason(2026, TODAY_KST);
        org.mockito.Mockito.verify(gameRepository, org.mockito.Mockito.times(1)).findTeamRankingsBySeason(2025, TODAY_KST);
        org.mockito.Mockito.verify(homePageTeamRepository, org.mockito.Mockito.times(1)).findAllById(any());
        org.mockito.Mockito.verify(userRepository, org.mockito.Mockito.times(1)).findById(7L);
    }

    @Test
    void getPrediction_fallsBackWhenRankingContextCacheIsCorrupted() {
        CacheManager cacheManager = mock(CacheManager.class);
        Cache contextCache = mock(Cache.class);
        Cache shareIdCache = mock(Cache.class);
        when(cacheManager.getCache(CacheConfig.RANKING_PREDICTION_CONTEXT)).thenReturn(contextCache);
        when(cacheManager.getCache(CacheConfig.RANKING_SHARE_IDS)).thenReturn(shareIdCache);
        when(contextCache.get("2026")).thenThrow(new SerializationException("broken cache payload"));

        UUID uniqueId = UUID.randomUUID();
        RankingPrediction prediction = new RankingPrediction("7", 2026, List.of("LG"));
        UserEntity user = UserEntity.builder()
                .id(7L)
                .uniqueId(uniqueId)
                .handle("@tester")
                .name("tester")
                .email("tester@example.com")
                .role("ROLE_USER")
                .build();
        when(rankingPredictionRepository.findByUserIdAndSeasonYear("7", 2026))
                .thenReturn(Optional.of(prediction));
        when(userRepository.findById(7L)).thenReturn(Optional.of(user));
        when(gameRepository.findTeamRankingsBySeason(2026, TODAY_KST)).thenReturn(List.of());
        when(gameRepository.findTeamRankingsBySeason(2025, TODAY_KST)).thenReturn(List.of());
        when(homePageTeamRepository.findAllById(any())).thenReturn(List.of());

        RankingPredictionService localService = new RankingPredictionService(
                rankingPredictionRepository,
                gameRepository,
                homePageTeamRepository,
                userRepository,
                cacheManager,
                notificationService);
        localService.setClock(KST_EARLY_MORNING_CLOCK);

        RankingPredictionResponseDto response = localService.getPrediction("7", 2026);

        assertThat(response.getShareId()).isEqualTo(uniqueId.toString());
        verify(contextCache).evict("2026");
        verify(contextCache).put(eq("2026"), any(RankingPredictionContextSnapshot.class));
    }

    @Test
    void getPrediction_ignoresRankingContextCacheWriteFailure() {
        CacheManager cacheManager = mock(CacheManager.class);
        Cache contextCache = mock(Cache.class);
        Cache shareIdCache = mock(Cache.class);
        when(cacheManager.getCache(CacheConfig.RANKING_PREDICTION_CONTEXT)).thenReturn(contextCache);
        when(cacheManager.getCache(CacheConfig.RANKING_SHARE_IDS)).thenReturn(shareIdCache);
        when(contextCache.get("2026")).thenReturn(null);
        doThrow(new SerializationException("write failed")).when(contextCache)
                .put(eq("2026"), any(RankingPredictionContextSnapshot.class));

        UUID uniqueId = UUID.randomUUID();
        RankingPrediction prediction = new RankingPrediction("7", 2026, List.of("LG"));
        UserEntity user = UserEntity.builder()
                .id(7L)
                .uniqueId(uniqueId)
                .handle("@tester")
                .name("tester")
                .email("tester@example.com")
                .role("ROLE_USER")
                .build();
        when(rankingPredictionRepository.findByUserIdAndSeasonYear("7", 2026))
                .thenReturn(Optional.of(prediction));
        when(userRepository.findById(7L)).thenReturn(Optional.of(user));
        when(gameRepository.findTeamRankingsBySeason(2026, TODAY_KST)).thenReturn(List.of());
        when(gameRepository.findTeamRankingsBySeason(2025, TODAY_KST)).thenReturn(List.of());
        when(homePageTeamRepository.findAllById(any())).thenReturn(List.of());

        RankingPredictionService localService = new RankingPredictionService(
                rankingPredictionRepository,
                gameRepository,
                homePageTeamRepository,
                userRepository,
                cacheManager,
                notificationService);
        localService.setClock(KST_EARLY_MORNING_CLOCK);

        RankingPredictionResponseDto response = localService.getPrediction("7", 2026);

        assertThat(response.getShareId()).isEqualTo(uniqueId.toString());
        verify(contextCache).put(eq("2026"), any(RankingPredictionContextSnapshot.class));
        verify(contextCache).evict("2026");
    }

    @Test
    void getPrediction_throwsNotFoundWhenMissing() {
        when(rankingPredictionRepository.findByUserIdAndSeasonYear("7", 2026))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> rankingPredictionService.getPrediction("7", 2026))
                .isInstanceOf(NotFoundBusinessException.class)
                .hasMessageContaining("저장된 시즌 순위 예측을 찾을 수 없습니다.");
    }

    @Test
    void savePrediction_rejectsDuplicateTeamCodes() {
        try (MockedStatic<SeasonUtils> seasonUtils = Mockito.mockStatic(SeasonUtils.class)) {
            seasonUtils.when(SeasonUtils::isPredictionPeriod).thenReturn(true);
            seasonUtils.when(SeasonUtils::getCurrentPredictionSeason).thenReturn(2026);

            RankingPredictionRequestDto request = new RankingPredictionRequestDto();
            request.setSeasonYear(2026);
            request.setTeamIdsInOrder(List.of("LG", "DB", "SSG", "KT", "KH", "NC", "SS", "LT", "KIA", "LG"));

            assertThatThrownBy(() -> rankingPredictionService.savePrediction(request, "7"))
                    .isInstanceOf(BadRequestBusinessException.class)
                    .hasMessageContaining("중복 없이 10개 팀을 모두 선택해야 합니다.");
        }
    }

    @Test
    void savePrediction_rejectsUnsupportedTeamCodes() {
        try (MockedStatic<SeasonUtils> seasonUtils = Mockito.mockStatic(SeasonUtils.class)) {
            seasonUtils.when(SeasonUtils::isPredictionPeriod).thenReturn(true);
            seasonUtils.when(SeasonUtils::getCurrentPredictionSeason).thenReturn(2026);

            RankingPredictionRequestDto request = new RankingPredictionRequestDto();
            request.setSeasonYear(2026);
            request.setTeamIdsInOrder(List.of("LG", "DB", "SSG", "KT", "KH", "NC", "SS", "LT", "KIA", "XYZ"));

            assertThatThrownBy(() -> rankingPredictionService.savePrediction(request, "7"))
                    .isInstanceOf(BadRequestBusinessException.class)
                    .hasMessageContaining("지원하지 않는 팀 코드가 포함되어 있습니다.");
        }
    }

    @Test
    void settleSeason_computesExactMatchCountAgainstFinalStandings() {
        RankingPrediction prediction = new RankingPrediction(
                "7", 2026,
                List.of("LG", "DB", "SSG", "KT", "KH", "NC", "SS", "LT", "KIA", "HH"));

        when(rankingPredictionRepository.findBySeasonYearAndSettledAtIsNull(2026))
                .thenReturn(new java.util.ArrayList<>(List.of(prediction)));
        when(gameRepository.findTeamRankingsBySeason(2026, TODAY_KST)).thenReturn(List.<Object[]>of(
                new Object[] { 1, "LG" },
                new Object[] { 2, "SSG" }, // 예측은 3위였으므로 불일치
                new Object[] { 3, "DB" },
                new Object[] { 4, "KT" },
                new Object[] { 5, "KH" },
                new Object[] { 6, "NC" },
                new Object[] { 7, "SS" },
                new Object[] { 8, "LT" },
                new Object[] { 9, "KIA" },
                new Object[] { 10, "HH" }));

        int settledCount = rankingPredictionService.settleSeason(2026);

        assertThat(settledCount).isEqualTo(1);
        assertThat(prediction.getSettledAt()).isNotNull();
        // LG(1), KT(4), KH(5), NC(6), SS(7), LT(8), KIA(9), HH(10) 8개 적중, DB/SSG는 순서가 어긋남
        assertThat(prediction.getExactMatchCount()).isEqualTo(8);
        verify(rankingPredictionRepository).saveAll(List.of(prediction));
        verify(notificationService).createNotification(
                7L,
                com.example.notification.entity.Notification.NotificationType.RANKING_PREDICTION_SETTLED,
                "2026 시즌 순위 예측 결과",
                "예측한 10개 팀 중 8개 순위를 정확히 맞췄어요!",
                prediction.getId());
    }

    @Test
    void settleSeason_continuesBatchWhenNotificationFailsForOneUser() {
        RankingPrediction predictionA = new RankingPrediction(
                "7", 2026,
                List.of("LG", "DB", "SSG", "KT", "KH", "NC", "SS", "LT", "KIA", "HH"));
        RankingPrediction predictionB = new RankingPrediction(
                "8", 2026,
                List.of("LG", "DB", "SSG", "KT", "KH", "NC", "SS", "LT", "KIA", "HH"));

        when(rankingPredictionRepository.findBySeasonYearAndSettledAtIsNull(2026))
                .thenReturn(new java.util.ArrayList<>(List.of(predictionA, predictionB)));
        when(gameRepository.findTeamRankingsBySeason(2026, TODAY_KST)).thenReturn(List.<Object[]>of(
                new Object[] { 1, "LG" }, new Object[] { 2, "DB" }, new Object[] { 3, "SSG" },
                new Object[] { 4, "KT" }, new Object[] { 5, "KH" }, new Object[] { 6, "NC" },
                new Object[] { 7, "SS" }, new Object[] { 8, "LT" }, new Object[] { 9, "KIA" },
                new Object[] { 10, "HH" }));
        org.mockito.Mockito.doThrow(new RuntimeException("notification service down"))
                .when(notificationService)
                .createNotification(
                        org.mockito.ArgumentMatchers.eq(7L),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any());

        int settledCount = rankingPredictionService.settleSeason(2026);

        assertThat(settledCount).isEqualTo(2);
        assertThat(predictionA.getSettledAt()).isNotNull();
        assertThat(predictionB.getSettledAt()).isNotNull();
        verify(notificationService).createNotification(
                org.mockito.ArgumentMatchers.eq(8L),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void settleSeason_skipsWhenNoUnsettledPredictions() {
        when(rankingPredictionRepository.findBySeasonYearAndSettledAtIsNull(2026))
                .thenReturn(List.of());

        int settledCount = rankingPredictionService.settleSeason(2026);

        assertThat(settledCount).isEqualTo(0);
        verify(gameRepository, org.mockito.Mockito.never()).findTeamRankingsBySeason(
                org.mockito.ArgumentMatchers.anyInt(), any(LocalDate.class));
    }

    @Test
    void settleSeason_skipsWhenFinalStandingsAreIncomplete() {
        RankingPrediction prediction = new RankingPrediction(
                "7", 2026,
                List.of("LG", "DB", "SSG", "KT", "KH", "NC", "SS", "LT", "KIA", "HH"));

        when(rankingPredictionRepository.findBySeasonYearAndSettledAtIsNull(2026))
                .thenReturn(new java.util.ArrayList<>(List.of(prediction)));
        // 팀 순위가 일부만 확보된 상황 (내부 DB 동기화 미완료)
        when(gameRepository.findTeamRankingsBySeason(2026, TODAY_KST)).thenReturn(List.<Object[]>of(
                new Object[] { 1, "LG" },
                new Object[] { 2, "SSG" }));

        int settledCount = rankingPredictionService.settleSeason(2026);

        assertThat(settledCount).isEqualTo(0);
        assertThat(prediction.getSettledAt()).isNull();
        assertThat(prediction.getExactMatchCount()).isNull();
        verify(rankingPredictionRepository, org.mockito.Mockito.never()).saveAll(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void savePrediction_mapsUniqueConstraintViolationToConflict() {
        try (MockedStatic<SeasonUtils> seasonUtils = Mockito.mockStatic(SeasonUtils.class)) {
            seasonUtils.when(SeasonUtils::isPredictionPeriod).thenReturn(true);
            seasonUtils.when(SeasonUtils::getCurrentPredictionSeason).thenReturn(2026);

            RankingPredictionRequestDto request = new RankingPredictionRequestDto();
            request.setSeasonYear(2026);
            request.setTeamIdsInOrder(List.of("LG", "DB", "SSG", "KT", "KH", "NC", "SS", "LT", "KIA", "HH"));

            when(rankingPredictionRepository.existsByUserIdAndSeasonYear("7", 2026))
                    .thenReturn(false);
            when(rankingPredictionRepository.saveAndFlush(org.mockito.ArgumentMatchers.any(RankingPrediction.class)))
                    .thenThrow(new DataIntegrityViolationException("violates uk_rank_pred_user_season"));

            assertThatThrownBy(() -> rankingPredictionService.savePrediction(request, "7"))
                    .isInstanceOf(ConflictBusinessException.class)
                    .hasMessageContaining("이미");
        }
    }
}
